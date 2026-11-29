//! Raw tokio HTTP/1.1 closed-loop client: the same algorithm as hpbench.c (pre-encoded requests, one write per read
//! batch), on tokio's async runtime. Like hpbench.c it has a "raw" parse mode (substring search for the end of the
//! headers and Content-Length) and a "full" one, which parses every response with httparse (hyper's parser) and frames
//! bodies like a real HTTP/1.1 client: Content-Length, or chunked transfer-encoding.

#[path = "../common.rs"]
mod common;

use common::{Args, Stats, MEASURING, STOPPED, WARMUP};
use memchr::memmem;
use std::collections::VecDeque;
use std::sync::atomic::{AtomicU8, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;

const REQUEST: &[u8] = b"GET / HTTP/1.1\r\nHost: localhost\r\n\r\n";
const READ_BUFFER: usize = 256 * 1024;

fn content_length(headers: &[u8]) -> usize {
    const NAME: &[u8] = b"\ncontent-length:";
    headers
        .windows(NAME.len())
        .position(|w| w.eq_ignore_ascii_case(NAME))
        .map(|at| {
            headers[at + NAME.len()..]
                .iter()
                .skip_while(|b| **b == b' ')
                .take_while(|b| b.is_ascii_digit())
                .fold(0usize, |n, b| n * 10 + (b - b'0') as usize)
        })
        .unwrap_or(0)
}

const MAX_HEADERS: usize = 64;

enum Body {
    Headers,
    Length(usize),
    ChunkSize,
    // Data left in the current chunk, including its trailing CRLF.
    ChunkData(usize),
    Trailers,
}

fn has_token(value: &[u8], token: &[u8]) -> bool {
    value.windows(token.len()).any(|w| w.eq_ignore_ascii_case(token))
}

/// Consumes complete responses from `buffer[*start..end]` with httparse; returns how many completed.
fn parse_full(buffer: &[u8], start: &mut usize, end: usize, body: &mut Body, failures: &mut u64) -> usize {
    let mut completed = 0;
    loop {
        match body {
            Body::Headers => {
                let mut headers = [httparse::EMPTY_HEADER; MAX_HEADERS];
                let mut response = httparse::Response::new(&mut headers);
                let consumed = match response.parse(&buffer[*start..end]).expect("malformed response") {
                    httparse::Status::Complete(n) => n,
                    httparse::Status::Partial => return completed,
                };
                if response.code != Some(200) {
                    *failures += 1;
                }
                let mut length: Option<usize> = None;
                let mut chunked = false;
                let mut close = response.version == Some(0);
                for header in response.headers.iter() {
                    if header.name.eq_ignore_ascii_case("content-length") {
                        length = std::str::from_utf8(header.value).ok().and_then(|v| v.trim().parse().ok());
                    } else if header.name.eq_ignore_ascii_case("transfer-encoding") {
                        chunked = has_token(header.value, b"chunked");
                    } else if header.name.eq_ignore_ascii_case("connection") {
                        close = has_token(header.value, b"close") || (close && !has_token(header.value, b"keep-alive"));
                    }
                }
                if close || (!chunked && length.is_none()) {
                    // A close-delimited body would end the connection; this benchmark keeps connections open.
                    *failures += 1;
                }
                *start += consumed;
                *body = if chunked { Body::ChunkSize } else { Body::Length(length.unwrap_or(0)) };
            }
            Body::Length(remaining) => {
                let take = (*remaining).min(end - *start);
                *start += take;
                *remaining -= take;
                if *remaining > 0 {
                    return completed;
                }
                *body = Body::Headers;
                completed += 1;
            }
            Body::ChunkSize => match httparse::parse_chunk_size(&buffer[*start..end]).expect("malformed chunk") {
                httparse::Status::Complete((consumed, 0)) => {
                    *start += consumed;
                    *body = Body::Trailers;
                }
                httparse::Status::Complete((consumed, size)) => {
                    *start += consumed;
                    *body = Body::ChunkData(size as usize + 2);
                }
                httparse::Status::Partial => return completed,
            },
            Body::ChunkData(remaining) => {
                let take = (*remaining).min(end - *start);
                *start += take;
                *remaining -= take;
                if *remaining > 0 {
                    return completed;
                }
                *body = Body::ChunkSize;
            }
            Body::Trailers => {
                let mut trailers = [httparse::EMPTY_HEADER; MAX_HEADERS];
                match httparse::parse_headers(&buffer[*start..end], &mut trailers).expect("malformed trailers") {
                    httparse::Status::Complete((consumed, _)) => {
                        *start += consumed;
                        *body = Body::Headers;
                        completed += 1;
                    }
                    httparse::Status::Partial => return completed,
                }
            }
        }
    }
}

async fn connection(address: String, depth: usize, full_parse: bool, phase: Arc<AtomicU8>) -> Stats {
    let mut stream = TcpStream::connect(&address).await.expect("connect");
    stream.set_nodelay(true).unwrap();
    let batch = REQUEST.repeat(depth);
    let header_end = memmem::Finder::new(b"\r\n\r\n");
    let mut stats = Stats::new();
    let mut sent: VecDeque<Instant> = VecDeque::with_capacity(depth);
    let mut buffer = vec![0u8; READ_BUFFER];
    let (mut start, mut end) = (0usize, 0usize);
    let mut body_remaining: Option<usize> = None;
    let mut body = Body::Headers;

    let now = Instant::now();
    sent.extend(std::iter::repeat(now).take(depth));
    stream.write_all(&batch).await.expect("write");

    while phase.load(Ordering::Relaxed) != STOPPED {
        if READ_BUFFER - end < 64 * 1024 {
            buffer.copy_within(start..end, 0);
            end -= start;
            start = 0;
        }
        let n = stream.read(&mut buffer[end..]).await.expect("read");
        if n == 0 {
            break;
        }
        end += n;
        let received = Instant::now();

        let mut completed = 0;
        if full_parse {
            completed = parse_full(&buffer, &mut start, end, &mut body, &mut stats.failures);
            for _ in 0..completed {
                stats.record(&phase, received - sent.pop_front().unwrap());
            }
        }
        while !full_parse {
            if body_remaining.is_none() {
                let Some(at) = header_end.find(&buffer[start..end]) else { break };
                let headers = &buffer[start..start + at + 4];
                if headers.len() < 12 || &headers[9..12] != b"200" {
                    stats.failures += 1;
                }
                body_remaining = Some(content_length(headers));
                start += at + 4;
            }
            let remaining = body_remaining.unwrap();
            let available = end - start;
            if remaining > available {
                body_remaining = Some(remaining - available);
                start = end;
                break;
            }
            start += remaining;
            body_remaining = None;
            stats.record(&phase, received - sent.pop_front().unwrap());
            completed += 1;
        }
        if start == end {
            start = 0;
            end = 0;
        }

        if completed > 0 && phase.load(Ordering::Relaxed) != STOPPED {
            let now = Instant::now();
            sent.extend(std::iter::repeat(now).take(completed));
            stream.write_all(&batch[..REQUEST.len() * completed]).await.expect("write");
        }
    }
    stats
}

fn main() {
    let args = Args::parse();
    let runtime = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(args.threads)
        .enable_all()
        .build()
        .unwrap();
    let phase = Arc::new(AtomicU8::new(WARMUP));

    let tasks: Vec<_> = (0..args.connections)
        .map(|_| runtime.spawn(connection(args.address.clone(), args.depth, args.full_parse, phase.clone())))
        .collect();

    std::thread::sleep(Duration::from_secs(args.warmup));
    let cpu_start = common::cpu_seconds();
    let start = Instant::now();
    phase.store(MEASURING, Ordering::Relaxed);
    std::thread::sleep(Duration::from_secs(args.measure));
    phase.store(STOPPED, Ordering::Relaxed);
    let seconds = start.elapsed().as_secs_f64();
    let cpu = common::cpu_seconds() - cpu_start;

    let mut total = Stats::new();
    runtime.block_on(async {
        for task in tasks {
            total.merge(&task.await.unwrap());
        }
    });
    common::print_result(&args, &total, seconds, cpu);
}
