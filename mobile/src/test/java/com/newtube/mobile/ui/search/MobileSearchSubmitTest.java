package com.newtube.mobile.ui.search;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Intent;
import android.net.Uri;
import android.view.KeyEvent;
import android.view.inputmethod.EditorInfo;

import com.liskovsoft.smartyoutubetv2.common.utils.IntentExtractor;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE, application = Application.class)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class MobileSearchSubmitTest {
    @Test
    public void acceptsSoftKeyboardSearchAction() {
        assertTrue(MobileSearchActivity.isSearchSubmission(
                EditorInfo.IME_ACTION_SEARCH, KeyEvent.KEYCODE_UNKNOWN, -1));
    }

    @Test
    public void acceptsHardwareEnterOnKeyUp() {
        assertTrue(MobileSearchActivity.isSearchSubmission(
                EditorInfo.IME_NULL, KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_UP));
    }

    @Test
    public void ignoresHardwareEnterKeyDownToAvoidDoubleSubmit() {
        assertFalse(MobileSearchActivity.isSearchSubmission(
                EditorInfo.IME_NULL, KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_DOWN));
    }

    @Test
    public void ignoresUnrelatedKey() {
        assertFalse(MobileSearchActivity.isSearchSubmission(
                EditorInfo.IME_NULL, KeyEvent.KEYCODE_A, KeyEvent.ACTION_UP));
    }

    @Test
    public void parsesYouTubeAndMusicUrlsButIgnoresPlainQueries() {
        Uri watch = MobileSearchActivity.parseYouTubeSearchUrl("https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=42s");
        assertNotNull(watch);
        assertEquals("dQw4w9WgXcQ", IntentExtractor.extractVideoId(new Intent(Intent.ACTION_VIEW, watch)));

        Uri shortUrl = MobileSearchActivity.parseYouTubeSearchUrl("youtu.be/dQw4w9WgXcQ");
        assertNotNull(shortUrl);
        assertEquals("dQw4w9WgXcQ", IntentExtractor.extractVideoId(new Intent(Intent.ACTION_VIEW, shortUrl)));

        Uri musicUrl = MobileSearchActivity.parseYouTubeSearchUrl("https://music.youtube.com/playlist?list=PL1234567890");
        assertNotNull(musicUrl);
        assertEquals("music.youtube.com", musicUrl.getHost());

        assertNull(MobileSearchActivity.parseYouTubeSearchUrl("youtube.com tutorial"));
        assertNull(MobileSearchActivity.parseYouTubeSearchUrl("https://example.com/watch?v=dQw4w9WgXcQ"));
    }
}
