//! Small bounded PCM queue and linear resampler.
//!
//! Kept independent of the audio backend so the DSP can be tested on Linux.
//! The playback thread must not allocate or block.

use std::collections::VecDeque;

pub struct AudioQueue {
    samples: VecDeque<f32>,
    source_rate: u32,
    output_rate: u32,
    prebuffer: usize,
    max_buffer: usize,
    current: f32,
    next: f32,
    phase: f64,
    started: bool,
    pub(crate) trim_frames: u64,
    pub(crate) underruns: u64,
}

impl AudioQueue {
    pub fn new(source_rate: u32, output_rate: u32, buffer_ms: u32) -> Self {
        let prebuffer = ((source_rate as u64 * buffer_ms as u64) / 1000).max(2) as usize;
        // Cap queue tightly so clock drift or bursts never accumulate 200ms+ of stale audio.
        let headroom = ((source_rate as u64 * 20) / 1000).max(2) as usize;
        let max_buffer = prebuffer.saturating_add(headroom);
        Self {
            samples: VecDeque::with_capacity(max_buffer),
            source_rate,
            output_rate,
            prebuffer,
            max_buffer,
            current: 0.0,
            next: 0.0,
            phase: 0.0,
            started: false,
            trim_frames: 0,
            underruns: 0,
        }
    }

    pub fn set_source_rate(&mut self, rate: u32, buffer_ms: u32) {
        self.trim_frames = 0;
        self.underruns = 0;
        self.source_rate = rate;
        self.prebuffer = ((rate as u64 * buffer_ms as u64) / 1000).max(2) as usize;
        let headroom = ((rate as u64 * 20) / 1000).max(2) as usize;
        self.max_buffer = self.prebuffer.saturating_add(headroom);
        self.clear();
        self.samples.reserve(self.max_buffer);
    }

    pub fn clear(&mut self) {
        self.samples.clear();
        self.started = false;
        self.phase = 0.0;
        self.current = 0.0;
        self.next = 0.0;
    }

    pub fn append_pcm16(&mut self, pcm: &[u8]) {
        // Trim before decoding so a stale network burst never allocates or holds
        // the playback lock while decoding samples that won't be played.
        let count = pcm.len() / 2;
        let pcm = if self.samples.len() + count > self.max_buffer {
            let newest = count.min(self.prebuffer);
            let keep = self.prebuffer - newest;
            let discard = self.samples.len().saturating_sub(keep);
            self.trim_frames += (discard + count - newest) as u64;
            self.samples.drain(..discard);
            &pcm[(count - newest) * 2..count * 2]
        } else {
            pcm
        };
        for pair in pcm.chunks_exact(2) {
            let sample = i16::from_le_bytes([pair[0], pair[1]]);
            self.samples.push_back(sample as f32 / 32768.0);
        }
    }

    /// Called once per output *frame*, not once per channel.
    pub fn next_sample(&mut self) -> f32 {
        if !self.started {
            if self.samples.len() < self.prebuffer {
                return 0.0;
            }
            self.current = self.samples.pop_front().unwrap_or(0.0);
            self.next = self.samples.pop_front().unwrap_or(0.0);
            self.phase = 0.0;
            self.started = true;
        }

        let value = self.current + (self.next - self.current) * self.phase as f32;
        self.phase += self.source_rate as f64 / self.output_rate as f64;

        while self.phase >= 1.0 {
            let Some(sample) = self.samples.pop_front() else {
                self.underruns += 1;
                self.started = false;
                self.phase = 0.0;
                return value;
            };
            self.current = self.next;
            self.next = sample;
            self.phase -= 1.0;
        }

        value
    }

    #[cfg(any(windows, test))]
    pub fn buffered_samples(&self) -> usize {
        self.samples.len()
    }
}

#[cfg(test)]
mod tests {
    use super::AudioQueue;

    fn pcm(samples: &[i16]) -> Vec<u8> {
        samples.iter().flat_map(|s| s.to_le_bytes()).collect()
    }

    #[test]
    fn silence_until_prebuffer_is_met() {
        let mut q = AudioQueue::new(1000, 1000, 4);
        q.append_pcm16(&pcm(&[100, 200, 300]));
        assert_eq!(q.next_sample(), 0.0);
        q.append_pcm16(&pcm(&[400, 500]));
        assert!((q.next_sample() - 100.0 / 32768.0).abs() < 0.0001);
    }

    #[test]
    fn linear_interpolation_on_upsampling() {
        let mut q = AudioQueue::new(1000, 2000, 2);
        q.append_pcm16(&pcm(&[0, 16000, 32000, 32000]));
        assert_eq!(q.next_sample(), 0.0);
        assert!((q.next_sample() - 8000.0 / 32768.0).abs() < 0.0001);
        assert!((q.next_sample() - 16000.0 / 32768.0).abs() < 0.0001);
    }

    #[test]
    fn buffer_has_strict_limit_even_with_large_input() {
        let mut q = AudioQueue::new(48000, 48000, 40);
        q.append_pcm16(&pcm(&vec![1000; 25000]));
        assert_eq!(q.buffered_samples(), 48000 * 40 / 1000);
    }

    #[test]
    fn congestion_keeps_latest_audio_not_stale_words() {
        let mut q = AudioQueue::new(1000, 1000, 15);
        q.append_pcm16(&pcm(&[1000; 30]));
        q.append_pcm16(&pcm(&[24000; 15]));
        assert_eq!(q.buffered_samples(), 15);
        assert!((q.next_sample() - 24000.0 / 32768.0).abs() < 0.0001);
    }

    #[test]
    fn resets_when_a_new_phone_connects() {
        let mut q = AudioQueue::new(48000, 48000, 40);
        q.append_pcm16(&pcm(&[1200; 3000]));
        q.set_source_rate(44100, 40);
        assert_eq!(q.buffered_samples(), 0);
        assert_eq!(q.next_sample(), 0.0);
    }

    #[test]
    fn underflow_returns_to_silence() {
        let mut q = AudioQueue::new(1000, 1000, 2);
        q.append_pcm16(&pcm(&[1234, 2345]));
        for _ in 0..20 {
            q.next_sample();
        }
        assert_eq!(q.next_sample(), 0.0);
    }
}
