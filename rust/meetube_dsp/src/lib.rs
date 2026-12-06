pub mod autoeq;
pub mod beats;
pub mod hrtf_tables;
pub mod jni_bridge;
pub mod spatial;
pub mod stft;

#[cfg(test)]
mod tests {
    use crate::autoeq::{filter_indices, parse_index_markdown};
    use crate::beats::OnsetsTracker;
    use crate::spatial::SpatialProcessor;
    use crate::stft::{FftWorkspace, CHUNK, DIMF, NFFT, T, TRIM};

    #[test]
    fn spatial_wide_never_clips_full_scale_out_of_phase() {
        let mut proc = SpatialProcessor::new();
        proc.configure(48_000, false);
        let frames = 48_000;
        let mut input = vec![0.0f32; frames * 2];
        for f in 0..frames {
            let s = 0.708 * (2.0 * std::f32::consts::PI * 1000.0 * f as f32 / 48_000.0).sin();
            input[f * 2] = s;
            input[f * 2 + 1] = -s;
        }
        let mut out = vec![0.0f32; frames * 2];
        let written = proc.process_f32(&input, &mut out, 0.0, 0.0, 1.0, true);
        assert_eq!(written, frames * 2);
        for &sample in &out {
            assert!(sample.abs() < 1.0, "clipped sample {}", sample);
        }
    }

    #[test]
    fn fft_6144_matches_direct_dft_and_roundtrips() {
        let mut ws = FftWorkspace::new();
        let mut real = vec![0.0f32; NFFT];
        let mut imag = vec![0.0f32; NFFT];
        let mut state: u64 = 0x9e37_79b9_7f4a_7c15;
        let orig: Vec<f32> = (0..NFFT)
            .map(|_| {
                state = state.wrapping_mul(6364136223846793005).wrapping_add(1);
                ((state >> 40) as f32 / 16_777_216.0) * 2.0 - 1.0
            })
            .collect();
        real.copy_from_slice(&orig);
        ws.transform(&mut real, &mut imag, false);

        // Verify a few DFT bins directly
        for &bin in &[0usize, 1, 7, 1024, 2047, 4099] {
            let mut re = 0.0f64;
            let mut im = 0.0f64;
            for (i, &x) in orig.iter().enumerate() {
                let ang = 2.0 * std::f64::consts::PI * (i * bin) as f64 / NFFT as f64;
                re += x as f64 * ang.cos();
                im -= x as f64 * ang.sin();
            }
            assert!(
                ((real[bin] as f64 - re).hypot(imag[bin] as f64 - im)) < 1e-2,
                "bin {} mismatch",
                bin
            );
        }

        ws.transform(&mut real, &mut imag, true);
        for i in 0..NFFT {
            assert!((real[i] - orig[i]).abs() < 1e-4);
            assert!(imag[i].abs() < 1e-4);
        }
    }

    #[test]
    fn karaoke_stft_istft_zero_vocals_preserves_signal() {
        let mut ws = FftWorkspace::new();
        let mut segment = vec![0.0f32; 2 * CHUNK];
        for f in 0..CHUNK {
            segment[f * 2] = (2.0 * std::f32::consts::PI * 440.0 * f as f32 / 48_000.0).sin() * 0.4;
            segment[f * 2 + 1] =
                (2.0 * std::f32::consts::PI * 660.0 * f as f32 / 48_000.0).cos() * 0.4;
        }
        let mut input = vec![0.0f32; 4 * DIMF * T];
        let vocals = vec![0.0f32; 4 * DIMF * T];
        let out_count = CHUNK - 2 * TRIM;
        let mut inst = vec![0.0f32; 2 * out_count];
        ws.analyze_chunk(&segment, &mut input);
        ws.synthesize_chunk(&segment, &vocals, &mut inst, out_count);
        for i in 0..inst.len() {
            assert!(
                (inst[i] - segment[2 * TRIM + i]).abs() < 1e-5,
                "sample {} diff",
                i
            );
        }
    }

    #[test]
    fn beat_tracker_detects_128_bpm_and_rejects_silence() {
        let rate = 48_000i32;
        let mut tracker = OnsetsTracker::new(rate);
        let period_samples = (60.0 / 128.0 * rate as f64) as usize;
        let mut buf = vec![0.0f32; rate as usize * 25];
        for (idx, s) in buf.iter_mut().enumerate() {
            let pos = idx % period_samples;
            if pos < 4800 {
                *s = (-(pos as f32) / 1600.0).exp() * (2.0 * std::f32::consts::PI * 55.0 * pos as f32 / rate as f32).sin() * 0.8;
            }
        }
        tracker.feed_f32(&buf);
        let grid = tracker.analyze(0.0).expect("should detect beat grid");
        let bpm = 60_000.0 / grid.period_ms;
        assert!((bpm - 128.0).abs() < 0.8, "got bpm {}", bpm);
        assert!(grid.strength >= 1.8);

        let silent = OnsetsTracker::new(rate);
        assert!(silent.analyze(0.0).is_none());
    }

    #[test]
    fn autoeq_index_parses_and_filters_multiword() {
        let md = "# Index\n\
            - [Sennheiser HD 650](./oratory1990/over-ear/Sennheiser%20HD%20650) by oratory1990\n\
            - [Sony WH-1000XM5](./crinacle/over-ear/Sony%20WH-1000XM5) by crinacle\n\
            - [Moondrop Chu II](./crinacle/in-ear/Moondrop%20Chu%20II) by crinacle\n";
        let parsed = parse_index_markdown(md);
        assert_eq!(parsed.len(), 3);
        assert_eq!(parsed[0].name, "Sennheiser HD 650");
        assert_eq!(parsed[0].source, "oratory1990");
        let corpus: Vec<String> = parsed.iter().map(|e| e.search_lower.clone()).collect();
        assert_eq!(filter_indices(&corpus, "sony crinacle"), vec![1]);
        assert_eq!(filter_indices(&corpus, "crinacle"), vec![1, 2]);
        assert_eq!(filter_indices(&corpus, ""), vec![0, 1, 2]);
    }
}
