package com.stuart.walkietalkie;

/** Process-wide handle to the live link so TalkService reuses it. Null when the link is down. */
public class LinkHolder {
    static volatile LinkClient client;
}
