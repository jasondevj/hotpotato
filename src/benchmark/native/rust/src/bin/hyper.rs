//! hyper (the HTTP stack under reqwest) with its pooled client: `connections` tasks each keep one request in flight,
//! so the pool settles on `connections` keep-alive connections. hyper's client does not pipeline; `depth` must be 1.

#[path = "../common.rs"]
mod common;

use bytes::Bytes;
use common::{Args, Stats, MEASURING, STOPPED, WARMUP};
use http_body_util::{BodyExt, Empty};
use hyper::Uri;
use hyper_util::client::legacy::Client;
use hyper_util::rt::TokioExecutor;
use std::sync::atomic::{AtomicU8, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

fn main() {
    let args = Args::parse();
    assert_eq!(args.depth, 1, "hyper's client does not pipeline");
    let runtime = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(args.threads)
        .enable_all()
        .build()
        .unwrap();
    let phase = Arc::new(AtomicU8::new(WARMUP));
    let uri: Uri = format!("http://{}/", args.address).parse().unwrap();

    let tasks: Vec<_> = runtime.block_on(async {
        let client: Client<_, Empty<Bytes>> = Client::builder(TokioExecutor::new())
            .pool_max_idle_per_host(args.connections)
            .build_http();
        (0..args.connections)
            .map(|_| {
                let (client, uri, phase) = (client.clone(), uri.clone(), phase.clone());
                tokio::spawn(async move {
                    let mut stats = Stats::new();
                    while phase.load(Ordering::Relaxed) != STOPPED {
                        let start = Instant::now();
                        match client.get(uri.clone()).await {
                            Ok(response) => {
                                let ok = response.status() == 200;
                                let body = response.into_body().collect().await;
                                if !ok || body.is_err() {
                                    stats.failures += 1;
                                }
                                stats.record(&phase, start.elapsed());
                            }
                            Err(_) => stats.failures += 1,
                        }
                    }
                    stats
                })
            })
            .collect()
    });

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
