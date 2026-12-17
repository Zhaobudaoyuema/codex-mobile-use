package com.tianshangfei.mobileuse.phone

/** Only stable codes cross Binder. Never include audio, numbers or exception messages. */
internal enum class AudioIssue(val label: String) {
    CALL_MODE_LOST("已退出系统通话模式"),
    UNMUTED("系统麦克风已取消静音"),
    OWNER_LOST("通话会话已释放"),
    SESSION_LIMIT("语音会话达到时限"),
    FRAME_TIMEOUT("后台音频帧超时"),
    ROUTE_CHANGED("电话音频路由已切换"),
    RECORDER_STOPPED("电话下行采集已停止"),
    READ_ERROR("电话下行读取失败"),
    READ_TIMEOUT("电话下行持续无数据"),
    WRITE_ERROR("电话上行写入失败"),
    WRITE_BACKLOG("电话上行持续积压"),
    FRAME_SIZE("音频帧长度异常"),
    HELPER_RELEASED("后台助手已释放通话"),
    HELPER_LOST("后台助手连接中断"),
    UNKNOWN("电话音频异常，原因不明")
}

/** A short non-blocking write can recover on the next tick. Bound the queue to
 * 400 ms, and only give a slow reader extra time if it is still making progress. */
internal class AudioWindow(start: Long) {
    private var progress = start
    private var completed = start
    private var pending = ByteArray(0)

    val pendingBytes get() = pending.size
    fun resetPlayback() { pending = ByteArray(0) }

    fun play(bytes: ByteArray, write: (ByteArray) -> Int): AudioIssue? {
        val data = if (pending.isEmpty()) bytes else pending + bytes
        if (data.size > 20 * DuplexProtocol.OUTPUT_BYTES) return AudioIssue.WRITE_BACKLOG
        val count = write(data)
        if (count !in 0..data.size) return AudioIssue.WRITE_ERROR
        pending = data.copyOfRange(count, data.size)
        return null
    }

    fun read(now: Long, count: Int, full: Boolean): AudioIssue? {
        if (count < 0) return AudioIssue.READ_ERROR
        if (count > 0) progress = now
        if (full) completed = now
        if (now - progress >= 1200 || now - completed >= 2000) return AudioIssue.READ_TIMEOUT
        return null
    }
}
