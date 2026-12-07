package com.u707t.panelfm.ui.editor

/*
 * 编辑器「整篇操作」的体积口径（纯常量 + 纯函数，不依赖 Android / Compose，可单测）。
 *
 * 背景（v2.8.8）：格式化 / 行操作 / 大小写 / 换行符转换都是「读全文 → 算 → 整篇替换」。
 * 计算已经挪到后台，但 sora 的 `text.replace(...)` 只能在主线程做 —— 文档越大，这一次
 * 替换 + 撤销栈重建越久，几 MB 的 JSON 足以让系统判 ANR（用户口径的「卡住 / 闪退」）。
 * 所以在上限之外直接拒绝并说清楚，而不是硬着头皮卡住。
 */

/** 整篇重写类操作的文档上限（字符）。8M 字符 ≈ 8 MB ASCII / 24 MB 中文。 */
internal const val WHOLE_TEXT_OP_LIMIT_CHARS = 8_000_000

/** 格式化输入上限（字符）；输出预算另算（缩进展开后通常比输入大） */
internal const val FORMAT_INPUT_LIMIT_CHARS = 4_000_000

/** 格式化输出上限（字符） */
internal const val FORMAT_OUTPUT_LIMIT_CHARS = 8_000_000

/** 打开较大的文本时先画出「正在装载」的阈值（字符）：`setText` 会占住主线程，先让提示上屏 */
internal const val LOADING_NOTICE_CHARS = 500_000

/**
 * 超过整篇操作上限时的提示；未超限返回 null。
 *
 * 文案带上动作名与实际字符数，用户能判断是自己文件太大还是功能不支持；
 * 同时给出可行动的替代方案（查找替换分片处理）。
 */
internal fun wholeTextOpRefusal(chars: Int, label: String): String? =
    if (chars <= WHOLE_TEXT_OP_LIMIT_CHARS) {
        null
    } else {
        "文档有 $chars 字符，超过「$label」的整篇处理上限（$WHOLE_TEXT_OP_LIMIT_CHARS）；" +
            "可改用查找替换分片处理"
    }
