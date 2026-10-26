package com.stuart.walkietalkie;

/**
 * Process-wide handle to the live gadget link, published by
 * MainActivity while it is registered. Lets the widget's TalkService
 * send through the same connection instead of opening a competing
 * one. Null whenever the link is down.
 */
public class LinkHolder {
    static volatile LinkClient client;
}
