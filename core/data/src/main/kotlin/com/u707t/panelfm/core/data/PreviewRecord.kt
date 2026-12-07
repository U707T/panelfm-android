package com.u707t.panelfm.core.data

/** 清理旧恢复记录时按时间一并匹配，避免删掉用户刚重新打开同一文件的新记录。 */
internal fun previewRecordMatches(raw: String, expectedUri: String, expectedAt: Long? = null): Boolean {
    val first = raw.indexOf('|')
    val last = raw.lastIndexOf('|')
    if (first <= 0 || last <= first) return false
    return raw.substring(first + 1, last) == expectedUri &&
        (expectedAt == null || raw.substring(last + 1).toLongOrNull() == expectedAt)
}
