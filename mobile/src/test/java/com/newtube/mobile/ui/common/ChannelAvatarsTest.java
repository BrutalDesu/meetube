package com.newtube.mobile.ui.common;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class ChannelAvatarsTest {
    @Test
    public void upgradesSmallYouTubeAvatarSizesToMinimum176() {
        assertEquals(
                "https://yt3.ggpht.com/abc/s176-c-k-c0x00ffffff-no-rj",
                ChannelAvatars.highRes("https://yt3.ggpht.com/abc/s48-c-k-c0x00ffffff-no-rj"));
        assertEquals(
                "https://yt3.googleusercontent.com/ytc/AIdro_k=s176-c-k-c0x00ffffff-no-rj",
                ChannelAvatars.highRes("https://yt3.googleusercontent.com/ytc/AIdro_k=s68-c-k-c0x00ffffff-no-rj"));
        assertEquals(
                "https://lh3.googleusercontent.com/a/ACg8ocL=s176",
                ChannelAvatars.highRes("https://lh3.googleusercontent.com/a/ACg8ocL=s88"));
    }

    @Test
    public void keepsLargeAndNonGoogleAvatarUrlsUnchanged() {
        String hiRes = "https://yt3.ggpht.com/ytc/AIdro_k=s240-c-k-c0x00ffffff-no-rj";
        assertEquals(hiRes, ChannelAvatars.highRes(hiRes));

        String thirdParty = "https://example.com/avatar=s48.png";
        assertEquals(thirdParty, ChannelAvatars.highRes(thirdParty));

        assertNull(ChannelAvatars.highRes(null));
        assertEquals("", ChannelAvatars.highRes(""));
    }
}
