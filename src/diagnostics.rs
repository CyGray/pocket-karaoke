use crate::protocol::DiagnosticFrame;
use std::fs::{self, File};
use std::io::{self, BufWriter, Write};
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering::Relaxed};

pub(crate) const UNKNOWN_US: u64 = u64::MAX;

#[derive(Default)]
pub(crate) struct OutputStats {
    pub frames_per_callback: AtomicU64,
    pub playback_us_plus_one: AtomicU64,
    pub lock_misses: AtomicU64,
    pub stream_errors: AtomicU64,
}

pub fn folder() -> io::Result<PathBuf> {
    std::env::var_os("LOCALAPPDATA")
        .or_else(|| std::env::var_os("TEMP"))
        .map(PathBuf::from)
        .map(|p| p.join("PocketKaraoke").join("diagnostics"))
        .ok_or_else(|| io::Error::new(io::ErrorKind::NotFound, "Diagnostics folder unavailable"))
}

pub(crate) struct Report {
    file: BufWriter<File>,
    rows: u16,
    last_seq: Option<u32>,
    start_us: u64,
    last_arrival: Option<u64>,
    packets: u64,
    gap_max_us: u64,
    dropped: u64,
    app_wait_max_us: u64,
    network_lower_max_us: i64,
    network_upper_max_us: i64,
    clock_rtt_us: u32,
    output_baseline: (u64, u64),
}

impl Report {
    pub fn open(
        id: &str,
        mode: &str,
        buffer_ms: u32,
        config: &str,
        source_rate: u32,
        output: &OutputStats,
    ) -> io::Result<Self> {
        let dir = folder()?;
        fs::create_dir_all(&dir)?;
        let path = dir.join(format!("windows-{id}.txt"));
        let mut file = BufWriter::new(File::options().write(true).create_new(true).open(&path)?);
        writeln!(
            file,
            "pocket-karaoke {} windows session={} mode={} prebuffer_ms={} source_hz={} output={}",
            env!("CARGO_PKG_VERSION"),
            id,
            mode,
            buffer_ms,
            source_rate,
            config
        )?;
        file.flush()?;
        Ok(Self {
            file,
            rows: 0,
            last_seq: None,
            start_us: 0,
            last_arrival: None,
            packets: 0,
            gap_max_us: 0,
            dropped: 0,
            app_wait_max_us: 0,
            network_lower_max_us: i64::MIN,
            network_upper_max_us: i64::MIN,
            clock_rtt_us: 0,
            output_baseline: (
                output.lock_misses.load(Relaxed),
                output.stream_errors.load(Relaxed),
            ),
        })
    }

    pub fn observe(&mut self, frame: &DiagnosticFrame, arrival_us: u64) {
        self.packets += 1;
        let gap = arrival_us.saturating_sub(self.last_arrival.unwrap_or(arrival_us));
        self.gap_max_us = self.gap_max_us.max(gap);
        self.last_arrival = Some(arrival_us);
        let prev = self.last_seq.map_or(0, |x| x.saturating_add(1));
        self.dropped += u64::from(frame.seq.saturating_sub(prev));
        self.last_seq = Some(frame.seq);
        self.app_wait_max_us = self.app_wait_max_us.max(frame.send_us - frame.read_us);
        let (lower, upper) = frame.arrival_bounds_us(arrival_us);
        self.network_lower_max_us = self.network_lower_max_us.max(lower);
        self.network_upper_max_us = self.network_upper_max_us.max(upper);
        self.clock_rtt_us = frame.hello_rtt_us;
    }

    pub fn due(&self, elapsed_us: u64) -> bool {
        self.rows < 1800 && elapsed_us.saturating_sub(self.start_us) >= 1_000_000
    }

    pub fn write(
        &mut self,
        arrival_us: u64,
        (queued, trimmed, underruns): (usize, u64, u64),
        output: &OutputStats,
    ) -> io::Result<()> {
        if self.rows >= 1800 || self.packets == 0 {
            return Ok(());
        }
        let playback = output
            .playback_us_plus_one
            .load(Relaxed)
            .checked_sub(1)
            .unwrap_or(UNKNOWN_US);
        writeln!(self.file, "t_us={} packets={} frame_seq_missing_total={} receive_gap_max_us={} phone_queue_max_us={} transport_max_bounds_us={},{} hello_rtt_us={} queue_depth_source_frames={} trim_source_frames_total={} underruns_total={} callback_frames={} host_playback_est_us={} lock_misses_total={} output_errors_total={}",
            arrival_us, self.packets, self.dropped, self.gap_max_us, self.app_wait_max_us,
            self.network_lower_max_us, self.network_upper_max_us, self.clock_rtt_us, queued, trimmed, underruns,
            output.frames_per_callback.load(Relaxed), if playback == UNKNOWN_US { "NA".into() } else { playback.to_string() },
            output.lock_misses.load(Relaxed).saturating_sub(self.output_baseline.0),
            output.stream_errors.load(Relaxed).saturating_sub(self.output_baseline.1))?;
        self.file.flush()?;
        self.rows += 1;
        self.start_us = arrival_us;
        self.packets = 0;
        self.gap_max_us = 0;
        self.app_wait_max_us = 0;
        self.network_lower_max_us = i64::MIN;
        self.network_upper_max_us = i64::MIN;
        Ok(())
    }

    pub fn finish(&mut self, reason: &str) {
        let _ = writeln!(self.file, "end={reason}");
        let _ = self.file.flush();
    }
}
