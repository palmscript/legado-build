package io.legado.app.help.readaloud

/**
 * 听感的现场记录。
 *
 * 听感这件事没法靠耳朵描述定位：到底“没变化”是因为参数太轻，还是因为处理根本没跑到音频上，
 * 只有把每次合成、每次处理的结果记下来才分得清。这里只留最后一条，显示在朗读设置里，
 * 屏幕阅读器进设置就会念出来，不用翻日志。
 */
object ReadAloudToneDiagnostics {

    @Volatile
    private var lastLine: String = "还没有朗读过"

    fun record(line: String) {
        lastLine = line
    }

    fun brief(): String = "上次：$lastLine"

    fun last(): String = lastLine
}
