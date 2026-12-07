package com.newtube.mobile.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.TrackGroup;
import androidx.media3.common.Tracks;

import com.google.common.collect.ImmutableList;

import android.app.Application;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE, application = Application.class)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class AudioPathMonitorTest {

    @Before
    public void setUp() {
        AudioPathMonitor.clearAddonStreamHint();
        AudioPathMonitor.clearRustEngineStatus();
        TrackGroup rawGroup = new TrackGroup(pcm(48_000, C.ENCODING_PCM_16BIT));
        AudioPathMonitor.onTracksChanged(new Tracks(ImmutableList.of(new Tracks.Group(
                rawGroup, true, new int[] {C.FORMAT_HANDLED}, new boolean[] {true}))));
    }

    @Test
    public void codecLabelsPreserveUpstreamFlacOpusAndAacLc() {
        assertEquals("FLAC", AudioPathMonitor.formatCodecLabel(format(MimeTypes.AUDIO_FLAC, null, 44_100)));
        assertEquals("Opus", AudioPathMonitor.formatCodecLabel(format(MimeTypes.AUDIO_OPUS, "opus", 48_000)));
        assertEquals("AAC-LC", AudioPathMonitor.formatCodecLabel(format(MimeTypes.AUDIO_AAC, "mp4a.40.2", 44_100)));
        assertEquals("AAC-HE SBR", AudioPathMonitor.formatCodecLabel(format(MimeTypes.AUDIO_AAC, "mp4a.40.5", 22_050)));
    }

    @Test
    public void decodedPcmDoesNotOverwriteKnownUpstreamCodecOrRate() {
        Format opus = format(MimeTypes.AUDIO_OPUS, "opus", 48_000);
        AudioPathMonitor.onInputFormatChanged(opus);
        AudioPathMonitor.onInputFormatChanged(pcm(48_000, C.ENCODING_PCM_16BIT));

        assertEquals("Opus", AudioPathMonitor.sourceCodec());
        assertEquals("Opus", AudioPathMonitor.formatCodecLabel(opus));
    }

    @Test
    public void selectedMedia3TrackRestoresRealContainerCodecWhenSinkPcmArrives() {
        Format aacLc = format(MimeTypes.AUDIO_AAC, "mp4a.40.2", 44_100);
        TrackGroup group = new TrackGroup(aacLc, format(MimeTypes.AUDIO_AAC, "mp4a.40.5", 22_050));
        int[] support = {C.FORMAT_HANDLED, C.FORMAT_HANDLED};
        boolean[] selected = {true, false};
        Tracks tracks = new Tracks(ImmutableList.of(new Tracks.Group(group, true, support, selected)));

        AudioPathMonitor.onTracksChanged(tracks);
        AudioPathMonitor.onInputFormatChanged(pcm(48_000, C.ENCODING_PCM_16BIT));

        assertEquals("AAC-LC", AudioPathMonitor.sourceCodec());

        AudioPathMonitor.setRustEngineStatus(true, 48_000, "PCM", 48_000, 16);
        String badge = AudioPathMonitor.badge();
        assertTrue(badge, badge.startsWith("AAC-LC"));
    }

    private static Format format(String mime, String codecs, int sampleRate) {
        Format.Builder builder = new Format.Builder()
                .setSampleMimeType(mime)
                .setSampleRate(sampleRate)
                .setChannelCount(2);
        if (codecs != null) builder.setCodecs(codecs);
        return builder.build();
    }

    private static Format pcm(int sampleRate, int pcmEncoding) {
        return new Format.Builder()
                .setSampleMimeType(MimeTypes.AUDIO_RAW)
                .setSampleRate(sampleRate)
                .setChannelCount(2)
                .setPcmEncoding(pcmEncoding)
                .build();
    }
}
