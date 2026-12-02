use std::sync::atomic::{AtomicU8, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::task::JoinHandle;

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
    pub per_thread: bool,
}

impl Args {
    pub fn parse() -> Args {
        let a: Vec<String> = std::env::args().collect();
        if !(10..=12).contains(&a.len()) {
            eprintln!("usage: {} <label> <scenario> <host> <port> <connections> <depth> <threads> <warmup-s> <measure-s> [raw|full] [shared|per-thread]", a[0]);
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
            per_thread: a.get(11).map(|m| m == "per-thread").unwrap_or(false),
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

/// Runs the closed loop: `spawn(n, phase)` starts n connection tasks on the current runtime. "shared" puts all of them
/// on one work-stealing runtime with `threads` workers, whose threads take turns polling a single I/O driver;
/// "per-thread" gives each of `threads` threads its own single-threaded runtime and a share of the connections, the
/// thread-per-core layout the C client and Netty's event loops use.
pub fn run<S>(args: &Args, spawn: S)
where
    S: Fn(usize, Arc<AtomicU8>) -> Vec<JoinHandle<Stats>> + Send + Sync + 'static,
{
    let phase = Arc::new(AtomicU8::new(WARMUP));
    let spawn = Arc::new(spawn);
    let finish: Box<dyn FnOnce() -> Stats> = if args.per_thread {
        let threads: Vec<_> = (0..args.threads)
            .map(|t| {
                let share = (t..args.connections).step_by(args.threads).count();
                let (spawn, phase) = (spawn.clone(), phase.clone());
                std::thread::spawn(move || {
                    let runtime = tokio::runtime::Builder::new_current_thread().enable_all().build().unwrap();
                    runtime.block_on(async move { collect(spawn(share, phase)).await })
                })
            })
            .collect();
        Box::new(move || {
            threads.into_iter().fold(Stats::new(), |mut total, thread| {
                total.merge(&thread.join().unwrap());
                total
            })
        })
    } else {
        let runtime = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(args.threads)
            .enable_all()
            .build()
            .unwrap();
        let tasks = runtime.block_on(async { spawn(args.connections, phase.clone()) });
        Box::new(move || runtime.block_on(collect(tasks)))
    };

    std::thread::sleep(Duration::from_secs(args.warmup));
    let cpu_start = cpu_seconds();
    let start = Instant::now();
    phase.store(MEASURING, Ordering::Relaxed);
    std::thread::sleep(Duration::from_secs(args.measure));
    phase.store(STOPPED, Ordering::Relaxed);
    let seconds = start.elapsed().as_secs_f64();
    let cpu = cpu_seconds() - cpu_start;
    print_result(args, &finish(), seconds, cpu);
}

async fn collect(tasks: Vec<JoinHandle<Stats>>) -> Stats {
    let mut total = Stats::new();
    for task in tasks {
        total.merge(&task.await.unwrap());
    }
    total
}
