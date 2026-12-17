package com.tianshangfei.mobileuse.background;

import android.os.ParcelFileDescriptor;
import android.view.Surface;

/** 仅供已校验 UID 的天上飞进程调用；故意不提供任意 shell 命令。 */
interface IFlyShell {
    int createDisplay(in Surface surface, int width, int height, int dpi) = 1;
    void releaseDisplay(int displayId) = 2;
    int launchApp(int displayId, String packageName) = 3;
    int visibleOnMainScreen(String packageName) = 4;
    boolean injectBack(int displayId) = 5;
    int[] identity() = 6;
    void releaseAll() = 7;
    void shutdown() = 8;
    boolean injectTap(int displayId, float x, float y) = 9;
    boolean injectLongPress(int displayId, float x, float y, long durationMs) = 10;
    boolean injectSwipe(int displayId, float startX, float startY, float endX, float endY, long durationMs) = 11;
    String observeDisplay(int displayId) = 12;
    int inputText(int displayId, String text) = 13;
    String currentPackageOnDisplay(int displayId) = 14;
    int getDisplayRotation(int displayId) = 15;
    int syncDisplayOrientation(int displayId) = 16;
    int takeFromMainScreen(int targetDisplayId, out String[] outPackage) = 17;
    int handoffToMainScreen(int sourceDisplayId, String packageName) = 18;
    void setAudioMuteEnabled(boolean enabled) = 19;
    void restoreAllMutedAudio() = 20;
    int openUrl(int displayId, String url, String packageName) = 21;
    boolean injectKey(int displayId, int keyCode) = 22;
    boolean injectDoubleTap(int displayId, float x, float y) = 23;
    boolean injectTouchEvent(int displayId, int action, float x, float y, long downTime) = 24;
    String packagesOnDisplay(int displayId) = 25;
    String collectDiagnostics() = 26;
    String installApkFromFd(in ParcelFileDescriptor apkFd, long apkSize) = 27;
    String callAudioPreflight() = 28;
    String openVoiceCall(IBinder owner) = 29;
    byte[] exchangeVoiceFrame(IBinder owner, in byte[] playback, boolean flush) = 30;
    void closeVoiceCall(IBinder owner) = 31;
    boolean setPhoneCompanion(boolean enabled) = 32;
    String voiceFrameFailure(IBinder owner) = 33;
    ParcelFileDescriptor openCallRecording(long dialTime, long answeredTime, String tail) = 34;
    int pendingVoiceBytes(IBinder owner) = 35;
    byte[] exchangeVoicePacket(IBinder owner, in byte[] playback, boolean flush) = 36;
}
