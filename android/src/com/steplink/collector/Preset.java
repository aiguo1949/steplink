package com.steplink.collector;

/**
 * 出厂预置：新手机装上 StepLink 什么都不用填，打开就自动连中转。
 * 这几项只是默认值——用户在自己的设置页里改了，就以用户填的为准。
 */
final class Preset {

    /** 中转服务器（不带 http:// 也行，连接时会自己补） */
    static final String SERVER = "127.0.0.1:8686";

    /** 中转房间号：两边一致才在同一个房间 */
    static final String ROOM = "DEMO";

    /** 中转加密码 */
    static final String TOKEN = "CHANGE_ME_TOKEN";

    private Preset() {
    }
}
