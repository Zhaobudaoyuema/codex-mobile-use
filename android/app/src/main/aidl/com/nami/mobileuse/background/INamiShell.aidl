package com.nami.mobileuse.background;

import android.view.Surface;

/** 仅供已校验 UID 的天上飞进程调用；故意不提供任意 shell 命令。 */
interface INamiShell {
    int createDisplay(in Surface surface, int width, int height, int dpi) = 1;
    void releaseDisplay(int displayId) = 2;
    int launchApp(int displayId, String packageName) = 3;
    int visibleOnMainScreen(String packageName) = 4;
    boolean injectBack(int displayId) = 5;
    int[] identity() = 6;
    void releaseAll() = 7;
    void shutdown() = 8;
}
