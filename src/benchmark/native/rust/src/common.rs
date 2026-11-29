use std::sync::atomic::{AtomicU8, Ordering};
use std::time::Duration;

pub const BUCKETS: usize = 200_000;

pub const WARMUP: u8 = 0;
pub const MEASURING: u8 = 1;
pub const STOPPED: u8 = 2;

pub struct Args {
    pub label: String,
    pub scenario: String,
    pub address: String,
    pub connections: usize,
    pub depth: usize,
    pub threads: usize,
    pub warmup: u64,
    pub measure: u64,
    // Only the raw client has parse modes; hyper always parses fully.
    #[allow(dead_code)]
    pub full_parse: bool,
}

impl Args {
    pub fn parse() -> Args {
        let a: Vec<String> = std::env::args().collect();
        if a.len() != 10 && a.len() != 11 {
            eprintln!("usage: {} <label> <scenario> <host> <port> <connections> <depth> <threads> <warmup-s> <measure-s> [raw|full]", a[0]);
            std::process::exit(2);
        }
        Args {
            label: a[1].clone(),
            scenario: a[2].clone(),
            address: format!("{}:{}", a[3], a[4]),
            connections: a[5].parse().unwrap(),
            depth: a[6].parse().unwrap(),
            threads: a[7].parse().unwrap(),
            warmup: a[8].parse().unwrap(),
            measure: a[9].parse().unwrap(),
            full_parse: a.get(10).map(|m| m == "full").unwrap_or(false),
        }
    }
}

#[derive(Default)]
pub struct Stats {
    pub completed: u64,
    pub failures: u64,
    pub histogram: Vec<u64>,
}

impl Stats {
    pub fn new() -> Stats {
        Stats { completed: 0, failures: 0, histogram: vec![0; BUCKETS + 1] }
    }

    pub fn record(&mut self, phase: &AtomicU8, latency: Duration) {
        if phase.load(Ordering::Relaxed) == MEASURING {
            let micros = latency.as_micros() as usize;
            self.histogram[micros.min(BUCKETS)] += 1;
            self.completed += 1;
        }
    }

    pub fn merge(&mut self, other: &Stats) {
        self.completed += other.completed;
        self.failures += other.failures;
        for (mine, theirs) in self.histogram.iter_mut().zip(&other.histogram) {
            *mine += theirs;
        }
    }

    fn percentile(&self, p: f64) -> f64 {
        let target = (self.completed as f64 * p).ceil() as u64;
        let mut seen = 0;
        for (bucket, count) in self.histogram.iter().enumerate() {
            seen += count;
            if seen >= target {
                return bucket as f64;
            }
        }
        BUCKETS as f64
    }
}

pub fn cpu_seconds() -> f64 {
    let mut usage: libc::rusage = unsafe { std::mem::zeroed() };
    unsafe { libc::getrusage(libc::RUSAGE_SELF, &mut usage) };
    let tv = |t: libc::timeval| t.tv_sec as f64 + t.tv_usec as f64 / 1e6;
    tv(usage.ru_utime) + tv(usage.ru_stime)
}

pub fn print_result(args: &Args, stats: &Stats, seconds: f64, cpu: f64) {
    let requests = stats.completed.max(1) as f64;
    println!(
        "RESULT {{\"label\":\"{}\",\"scenario\":\"{}\",\"requests\":{},\"failures\":{},\"seconds\":{:.3},\
         \"throughput\":{:.1},\"cpuUsPerReq\":{:.3},\"allocBytesPerReq\":0.0,\"gcCount\":0,\"gcMs\":0,\
         \"p50us\":{:.1},\"p90us\":{:.1},\"p99us\":{:.1},\"p999us\":{:.1},\"maxUs\":0.0,\"firstFailure\":\"\"}}",
        args.label, args.scenario, stats.completed, stats.failures, seconds, stats.completed as f64 / seconds,
        cpu * 1e6 / requests, stats.percentile(0.50), stats.percentile(0.90), stats.percentile(0.99),
        stats.percentile(0.999)
    );
}
