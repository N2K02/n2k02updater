package dev.n2k02.updater

/** Validate HTTP Range responses before appending to an untrusted partial APK. */
internal object DownloadResumePolicy {
    private val CONTENT_RANGE = Regex("bytes (\\d+)-(\\d+)/(\\d+)")

    data class Range(val start: Long, val end: Long, val total: Long)

    /** A gateway error is retried without destroying valid partial bytes. */
    fun shouldResetPartial(
        statusCode: Int, contentRange: String?, offset: Long, expectedSize: Long? = null,
    ): Boolean = statusCode == 200 || statusCode == 416 ||
        (statusCode == 206 && !canAppend(offset, statusCode, contentRange, expectedSize))

    fun canAppend(offset: Long, statusCode: Int, contentRange: String?, expectedSize: Long? = null): Boolean =
        acceptedRange(offset, statusCode, contentRange, expectedSize) != null

    fun acceptedRange(
        offset: Long, statusCode: Int, contentRange: String?, expectedSize: Long? = null,
        allowNative: Boolean = true,
    ): Range? {
        if (offset <= 0 || statusCode != 206) return null
        if(allowNative && contentRange!=null) {
            val result=NativeMetadataScanner.resumeRange(contentRange,offset,statusCode,expectedSize,UpdateCacheFiles.MAX_BYTES)
            if(result!=null) {
                if(result.size!=3)return null
                val (start,end,total)=result
                if(start!=offset||end<start||total<=end||total>UpdateCacheFiles.MAX_BYTES||
                    (expectedSize!=null&&total!=expectedSize))return null
                return Range(start,end,total)
            }
        }
        val parts = CONTENT_RANGE.matchEntire(contentRange.orEmpty()) ?: return null
        val start = parts.groupValues[1].toLongOrNull() ?: return null
        val end = parts.groupValues[2].toLongOrNull() ?: return null
        val total = parts.groupValues[3].toLongOrNull() ?: return null
        if (start != offset || end < start || total <= end || total > UpdateCacheFiles.MAX_BYTES ||
            (expectedSize != null && total != expectedSize)) return null
        return Range(start, end, total)
    }
}
