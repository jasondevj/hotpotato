//! hyper (the HTTP stack under reqwest) with its pooled client: `connections` tasks each keep one request in flight,
//! so the pool settles on `connections` keep-alive connections. hyper's client does not pipeline; `depth` must be 1.

#[path = "../common.rs"]
mod common;

use bytes::Bytes;
use common::{Args, Stats, STOPPED};
use http_body_util::{BodyExt, Empty};
use hyper::Uri;
use hyper_util::client::legacy::Client;
use hyper_util::rt::TokioExecutor;
use std::sync::atomic::Ordering;
use std::time::Instant;

fn main() {
    let args = Args::parse();
    assert_eq!(args.depth, 1, "hyper's client does not pipeline");
    let uri: Uri = format!("http://{}/", args.address).parse().unwrap();
    common::run(&args, move |connections, phase| {
        let client: Client<_, Empty<Bytes>> = Client::builder(TokioExecutor::new())
            .pool_max_idle_per_host(connections)
            .build_http();
        (0..connections)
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
}
