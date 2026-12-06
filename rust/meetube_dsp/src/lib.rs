pub mod aaudio;
pub mod autoeq;
pub mod automix;
pub mod beats;
pub mod bs2b;
pub mod convolver;
pub mod engine;
pub mod eq;
pub mod hrtf_tables;
pub mod jni_bridge;
pub mod lufs;
pub mod ringbuf;
pub mod scanner;
pub mod spatial;
pub mod spectrum;
pub mod stft;
pub mod symphonia_decoder;

#[cfg(test)]
mod tests {
    use crate::autoeq::{filter_indices, parse_index_markdown};
    use crate::beats::OnsetsTracker;
    use crate::eq::{BandSpec, FilterType, ParametricEqProcessor, ParametricEqProfile};
    use crate::spatial::SpatialProcessor;
    use crate::spectrum::{SpectrumAnalyzer, SPECTRUM_BANDS};
    use crate::stft::{FftWorkspace, CHUNK, DIMF, NFFT, T, TRIM};
    use std::f64::consts::PI;

    fn measure_sine_gain_db(
        proc: &mut ParametricEqProcessor,
        sample_rate: i32,
        freq_hz: f64,
    ) -> f64 {
        let frames = sample_rate as usize; // 1.0 second
        let mut buf = vec![0.0f32; frames * 2];
        for f in 0..frames {
            let s = (0.1 * (2.0 * std::f64::consts::PI * freq_hz * f as f64 / sample_rate as f64).sin()) as f32;
            buf[f * 2] = s;
            buf[f * 2 + 1] = s;
        }
        proc.process_f32(&mut buf);
        let half = frames / 2;
        let mut out_pow = 0.0f64;
        for f in half..frames {
            let s = buf[f * 2] as f64;
            out_pow += s * s;
        }
        let rms_out = (out_pow / (frames - half) as f64).sqrt();
        let rms_in = 0.1 / 2.0f64.sqrt();
        20.0 * (rms_out / rms_in).log10()
    }

    #[test]
    fn eq_biquad_gain_accuracy_center_and_shelf_across_sample_rates() {
        for &rate in &[44_100, 48_000, 96_000] {
            // Peaking bell +9 dB @ 1 kHz, Q 2.0
            let mut proc = ParametricEqProcessor::new(rate, 2);
            let profile = ParametricEqProfile {
                preamp_db: 0.0,
                auto_preamp: false,
                bypassed: false,
                bands: vec![BandSpec::new(true, FilterType::Peaking, 1000.0, 9.0, 2.0)],
            };
            proc.apply_profile(&profile);
            proc.snap_smoothing();
            let gain_1k = measure_sine_gain_db(&mut proc, rate, 1000.0);
            assert!(
                (gain_1k - 9.0).abs() < 0.2,
                "rate={} peaking 1k gain={} expected ~9.0",
                rate,
                gain_1k
            );

            // Analytical response check matches audio processing at shelf corners & notch
            let ls_prof = ParametricEqProfile {
                preamp_db: 0.0,
                auto_preamp: false,
                bypassed: false,
                bands: vec![BandSpec::new(true, FilterType::LowShelf, 120.0, 8.0, 0.707)],
            };
            proc.apply_profile(&ls_prof);
            proc.snap_smoothing();
            let gain_25 = measure_sine_gain_db(&mut proc, rate, 25.0);
            let gain_corner = measure_sine_gain_db(&mut proc, rate, 120.0);
            let gain_high = measure_sine_gain_db(&mut proc, rate, 5000.0);
            assert!((gain_25 - 8.0).abs() < 0.4, "rate={} ls passband={}", rate, gain_25);
            assert!((gain_corner - 4.0).abs() < 0.4, "rate={} ls half-gain corner={}", rate, gain_corner);
            assert!(gain_high.abs() < 0.2, "rate={} ls stopband={}", rate, gain_high);

            let resp = ls_prof.evaluate_response_db(rate as f64, &[25.0, 120.0, 5000.0]);
            assert!((resp[0] - 8.0).abs() < 0.2);
            assert!((resp[1] - 4.0).abs() < 0.15);
            assert!(resp[2].abs() < 0.05);
        }
    }

    #[test]
    fn eq_zero_nan_inf_across_extreme_q_gain_and_rapid_sweeps() {
        let mut proc = ParametricEqProcessor::new(48_000, 2);
        let freqs = [20.0, 20_000.0, 45.0, 19_500.0, 22.0, 12_000.0];
        let gains = [15.0, -15.0, 14.9, -14.9, 15.0, -15.0];
        let qs = [0.1, 18.0, 18.0, 0.1, 17.5, 0.12];

        for step in 0..60 {
            let idx = step % freqs.len();
            let p = ParametricEqProfile {
                preamp_db: if step % 2 == 0 { 12.0 } else { -24.0 },
                auto_preamp: step % 3 == 0,
                bypassed: step % 11 == 0,
                bands: vec![
                    BandSpec::new(true, FilterType::Peaking, freqs[idx], gains[idx], qs[idx]),
                    BandSpec::new(true, FilterType::LowShelf, freqs[(idx + 1) % freqs.len()], 15.0, 18.0),
                    BandSpec::new(true, FilterType::HighShelf, 18_500.0, -15.0, 0.1),
                    BandSpec::new(true, FilterType::Notch, 1000.0, 0.0, 18.0),
                    BandSpec::new(true, FilterType::HighPass, 35.0, 0.0, 0.707),
                    BandSpec::new(true, FilterType::LowPass, 18_000.0, 0.0, 1.5),
                ],
            };
            proc.apply_profile(&p);

            let mut chunk = vec![0.0f32; 256 * 2];
            for i in 0..256 {
                let s = ((2.0 * PI * 440.0 * i as f64 / 48_000.0).sin() * 0.9) as f32;
                chunk[i * 2] = s;
                chunk[i * 2 + 1] = -s;
            }
            if step == 5 {
                chunk[0] = f32::NAN;
                chunk[1] = f32::INFINITY;
            }
            proc.process_f32(&mut chunk);
            for (i, &sample) in chunk.iter().enumerate() {
                assert!(
                    sample.is_finite(),
                    "non-finite sample {} at step {} idx {}",
                    sample,
                    step,
                    i
                );
            }
        }
    }

    #[test]
    fn eq_soft_limiter_bounds_strictly_under_stacked_15db_boosts() {
        let mut proc = ParametricEqProcessor::new(48_000, 2);
        let profile = ParametricEqProfile {
            preamp_db: 12.0,
            auto_preamp: false, // Deliberately push extreme headroom overload
            bypassed: false,
            bands: vec![
                BandSpec::new(true, FilterType::Peaking, 100.0, 15.0, 1.0),
                BandSpec::new(true, FilterType::Peaking, 100.0, 15.0, 1.0),
                BandSpec::new(true, FilterType::LowShelf, 150.0, 15.0, 0.71),
            ],
        };
        proc.apply_profile(&profile);
        proc.snap_smoothing();

        let frames = 4096;
        let mut buf = vec![0.0f32; frames * 2];
        for f in 0..frames {
            let s = (0.98 * (2.0 * std::f64::consts::PI * 100.0 * f as f64 / 48_000.0).sin()) as f32;
            buf[f * 2] = s;
            buf[f * 2 + 1] = s;
        }
        proc.process_f32(&mut buf);
        for &s in &buf {
            assert!(s.is_finite() && s >= -1.0 && s <= 1.0, "out of bounds sample: {}", s);
        }
        // Verify Auto-Preamp actually lowers effective gain cleanly to prevent overload
        let auto_prof = ParametricEqProfile {
            auto_preamp: true,
            ..profile
        };
        assert!(auto_prof.effective_preamp_db(48_000.0) < -15.0);
    }

    #[test]
    fn eq_equalizer_apo_parser_handles_standard_and_malformed_inputs() {
        let valid = "\
            # Studio headphone curve\n\
            Preamp: -6.4 dB\n\
            Filter 1: ON LSC Fc 105 Hz Gain 4.5 dB Q 0.70\n\
            Filter 2: OFF PK Fc 250 Hz Gain -3.2 dB Q 1.40\n\
            Filter 3: ON HP Fc 30 Hz Q 0.707\n\
            Filter 4: ON NO Fc 6000 Hz Q 10.0\n\
            GARBAGE LINE THAT SHOULD BE SKIPPED\n\
            Filter 5: ON BADTYPE Fc 500 Hz Gain 2 dB Q 1\n\
            Filter 6: ON PK Fc -50 Hz Gain 2 dB Q 1\n";
        let parsed = ParametricEqProfile::parse_apo_txt(valid).expect("should parse valid lines");
        assert!((parsed.preamp_db - (-6.4)).abs() < 1e-6);
        assert_eq!(parsed.bands.len(), 4);
        assert!(parsed.bands[0].enabled);
        assert_eq!(parsed.bands[0].filter_type, FilterType::LowShelf);
        assert!(!parsed.bands[1].enabled);
        assert_eq!(parsed.bands[2].filter_type, FilterType::HighPass);
        assert_eq!(parsed.bands[3].filter_type, FilterType::Notch);

        let exported = parsed.export_apo_txt();
        let reparsed = ParametricEqProfile::parse_apo_txt(&exported).expect("roundtrip parse");
        assert_eq!(reparsed.bands.len(), 4);
        assert!((reparsed.preamp_db - parsed.preamp_db).abs() < 0.05);

        assert!(ParametricEqProfile::parse_apo_txt("<html>404 Not Found</html>").is_none());
        assert!(ParametricEqProfile::parse_apo_txt("").is_none());
    }

    #[test]
    fn eq_bypass_crossfade_and_notch_attenuation_are_smooth_and_accurate() {
        let rate = 48_000;
        let mut proc = ParametricEqProcessor::new(rate, 2);
        let notched = ParametricEqProfile {
            preamp_db: 0.0,
            auto_preamp: false,
            bypassed: false,
            bands: vec![BandSpec::new(true, FilterType::Notch, 1000.0, 0.0, 6.0)],
        };
        proc.apply_profile(&notched);
        proc.snap_smoothing();
        let gain_at_notch = measure_sine_gain_db(&mut proc, rate, 1000.0);
        assert!(gain_at_notch < -25.0, "notch attenuation only {}", gain_at_notch);

        // Switch smoothly from boosted state to Global Bypass with no step discontinuity > 0.05 between samples
        let boosted = ParametricEqProfile {
            preamp_db: 0.0,
            auto_preamp: false,
            bypassed: false,
            bands: vec![BandSpec::new(true, FilterType::Peaking, 200.0, 12.0, 1.0)],
        };
        proc.apply_profile(&boosted);
        proc.snap_smoothing();
        let mut warmup = vec![0.4f32; 2048 * 2];
        for f in 0..2048 {
            let s = (0.4 * (2.0 * PI * 200.0 * f as f64 / rate as f64).sin()) as f32;
            warmup[f * 2] = s;
            warmup[f * 2 + 1] = s;
        }
        proc.process_f32(&mut warmup);

        let bypassed = ParametricEqProfile {
            bypassed: true,
            ..boosted
        };
        proc.apply_profile(&bypassed);
        let mut transition = vec![0.0f32; 8192 * 2];
        for f in 0..8192 {
            let s = (0.4 * (2.0 * PI * 200.0 * (f + 2048) as f64 / rate as f64).sin()) as f32;
            transition[f * 2] = s;
            transition[f * 2 + 1] = s;
        }
        proc.process_f32(&mut transition);
        for f in 1..1000 {
            let step_diff = (transition[f * 2] - transition[(f - 1) * 2]).abs();
            assert!(step_diff < 0.05, "click detected at frame {}: {}", f, step_diff);
        }
        // Final quarter (128ms..170ms, well past 10ms tau exponential settle) matches dry signal
        for f in 6144..8192 {
            let dry = (0.4 * (2.0 * PI * 200.0 * (f + 2048) as f64 / rate as f64).sin()) as f32;
            assert!((transition[f * 2] - dry).abs() < 1e-4, "not bypassed at {}", f);
        }
    }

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

    #[test]
    fn spectrum_silent_input_is_zero_and_sine_sweep_peaks_expected_bands() {
        let rate = 48_000;
        let mut analyzer = SpectrumAnalyzer::new(rate);
        let mut bands = [1.0f32; SPECTRUM_BANDS];

        // Silent stereo PCM (4096 frames) -> strictly all zero bins
        let silence = vec![0.0f32; 4096 * 2];
        assert!(analyzer.process_f32_samples(&silence, 2, &mut bands));
        assert!(
            bands.iter().all(|&b| b == 0.0),
            "expected zero spectrum on silence, got {:?}",
            bands
        );

        // Sweep representative band centers: band 0 (~60 Hz), band 5 (~995 Hz), band 9 (~10 kHz)
        let checks = [(60.0f64, 0usize), (995.0f64, 5usize), (10_000.0f64, 9usize)];
        for &(freq, expected_band) in &checks {
            analyzer.reset();
            let frames = rate as usize; // 1.0 s settle window
            let mut stereo_f32 = vec![0.0f32; frames * 2];
            for f in 0..frames {
                let s = (0.5 * (2.0 * PI * freq * f as f64 / rate as f64).sin()) as f32;
                stereo_f32[f * 2] = s;
                stereo_f32[f * 2 + 1] = s;
            }
            assert!(analyzer.process_f32_samples(&stereo_f32, 2, &mut bands));
            let peak_idx = bands
                .iter()
                .enumerate()
                .max_by(|a, b| a.1.partial_cmp(b.1).unwrap())
                .map(|(i, _)| i)
                .unwrap();
            assert_eq!(
                peak_idx, expected_band,
                "f32 {} Hz peaked at band {} instead of {} ({:?})",
                freq, peak_idx, expected_band, bands
            );
            assert!(bands[expected_band] > 0.25, "weak peak {:?}", bands);
        }

        // Also validate little-endian i16 stereo byte path peaks at band 5 (~1 kHz)
        analyzer.reset();
        let frames = rate as usize;
        let mut bytes_i16 = Vec::with_capacity(frames * 4);
        for f in 0..frames {
            let s = ((0.5 * (2.0 * PI * 995.0 * f as f64 / rate as f64).sin()) * 32767.0)
                .round()
                .clamp(-32768.0, 32767.0) as i16;
            bytes_i16.extend_from_slice(&s.to_le_bytes());
            bytes_i16.extend_from_slice(&s.to_le_bytes());
        }
        assert!(analyzer.process_i16_bytes(&bytes_i16, 2, &mut bands));
        let peak_i16 = bands
            .iter()
            .enumerate()
            .max_by(|a, b| a.1.partial_cmp(b.1).unwrap())
            .map(|(i, _)| i)
            .unwrap();
        assert_eq!(peak_i16, 5, "i16 1kHz peak mismatch: {:?}", bands);
    }

    #[test]
    fn spectrum_and_beats_idle_gating_short_circuits_completely() {
        let rate = 48_000;
        let mut analyzer = SpectrumAnalyzer::new(rate);
        let mut loud = vec![0.0f32; 4096 * 2];
        for f in 0..4096 {
            let s = (0.7 * (2.0 * PI * 1000.0 * f as f64 / rate as f64).sin()) as f32;
            loud[f * 2] = s;
            loud[f * 2 + 1] = s;
        }
        let mut bands = [0.0f32; SPECTRUM_BANDS];
        assert!(analyzer.process_f32_samples(&loud, 2, &mut bands));
        assert!(bands[5] > 0.1);

        // When gated idle, processing short-circuits immediately and clears bins
        analyzer.set_active(false);
        let ran = analyzer.process_f32_samples(&loud, 2, &mut bands);
        assert!(!ran, "idle analyzer must short-circuit");
        assert!(
            bands.iter().all(|&b| b == 0.0),
            "idle analyzer must clear bins, got {:?}",
            bands
        );
        assert!(analyzer.bands().iter().all(|&b| b == 0.0));

        // Beat tracker idle gating ignores incoming audio and skips analyze()
        let mut tracker = OnsetsTracker::new(rate);
        tracker.set_active(false);
        let period = (60.0 / 128.0 * rate as f64) as usize;
        let mut kick = vec![0.0f32; rate as usize * 15];
        for (i, sample) in kick.iter_mut().enumerate() {
            if i % period < 2400 {
                *sample = 0.8;
            }
        }
        tracker.feed_f32(&kick);
        assert!(
            tracker.values.is_empty(),
            "idle OnsetsTracker must not accumulate onset frames"
        );
        assert!(tracker.analyze(0.0).is_none());

        // Re-enabling permits feeding & beat grid analysis again
        tracker.set_active(true);
        let mut pulse_train = vec![0.0f32; rate as usize * 18];
        for (idx, sample) in pulse_train.iter_mut().enumerate() {
            let pos = idx % period;
            if pos < 4800 {
                *sample = (-(pos as f32) / 1600.0).exp()
                    * (2.0 * std::f32::consts::PI * 55.0 * pos as f32 / rate as f32).sin()
                    * 0.8;
            }
        }
        tracker.feed_f32(&pulse_train);
        assert!(!tracker.values.is_empty());
        assert!(tracker.analyze(0.0).is_some());
        tracker.set_active(false);
        assert!(tracker.analyze(0.0).is_none());
    }
}
