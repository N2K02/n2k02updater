package dev.n2k02.updater

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadResumePolicyTest {
    @Test fun acceptsValidRangeWhenContinuingInterruptedDownload() {
        assertTrue(DownloadResumePolicy.canAppend(4096L, 206, "bytes 4096-8191/16384"))
    }

    @Test fun resetsWhenServerIgnoresRangeOrReportsError() {
        assertFalse(DownloadResumePolicy.canAppend(4096L, 200, null))
        assertFalse(DownloadResumePolicy.canAppend(4096L, 416, "bytes */16384"))
        assertFalse(DownloadResumePolicy.canAppend(0L, 206, "bytes 0-10/20"))
    }

    @Test fun gatewayFailuresPreservePartialApk() {
        for (status in listOf(408, 429, 500, 502, 503, 504)) {
            assertFalse(DownloadResumePolicy.shouldResetPartial(status, null, 4096L))
        }
    }

    @Test fun ignoredRangesAndMalformedPartialResponsesRestartCleanly() {
        assertTrue(DownloadResumePolicy.shouldResetPartial(200, null, 4096L))
        assertTrue(DownloadResumePolicy.shouldResetPartial(416, "bytes */16384", 4096L))
        assertTrue(DownloadResumePolicy.shouldResetPartial(206, "bad range", 4096L))
        assertFalse(DownloadResumePolicy.shouldResetPartial(206, "bytes 4096-8191/16384", 4096L))
    }

    @Test fun rejectsMismatchedOrTruncatedContentRanges() {
        assertFalse(DownloadResumePolicy.canAppend(4096L, 206, "bytes 0-8191/16384"))
        assertFalse(DownloadResumePolicy.canAppend(4096L, 206, "bytes 4096-1000/16384"))
        assertFalse(DownloadResumePolicy.canAppend(4096L, 206, "bytes 4096-16384/16384"))
        assertFalse(DownloadResumePolicy.canAppend(4096L, 206, "bytes 4096-8191/*"))
        assertFalse(DownloadResumePolicy.canAppend(4096L, 206, "garbled"))
        assertFalse(DownloadResumePolicy.canAppend(4096L, 206, null))
        assertFalse(DownloadResumePolicy.canAppend(4096L, 206, "bytes 4096-8191/1099511627776"))
    }
    @Test fun nativeResumeMatchesManagedAndRequiresActualJniInHostBuild(){
        val rng=kotlin.random.Random(432)
        val required=System.getProperty("n2k02.updater.metadata.native.required")=="true"
        if(required)assertTrue(NativeMetadataScanner.available)
        val cap=UpdateCacheFiles.MAX_BYTES
        repeat(2000){i->
            val start=rng.nextLong(1,cap)
            val end=rng.nextLong(start,cap)
            val total=rng.nextLong(end+1,cap+1)
            val raw=when(i%8){
                0->"bytes $start-$end/$total"
                1->"bytes 000$start-$end/$total"
                2->"bytes $start-$end/$total "
                3->"bytes $start-$end/*"
                4->"bytes $start-$end/9223372036854775808"
                5->"bytes $start-$end/$end"
                6->"bytes $start-$end/$total\n"
                else->"bytes $start-$end/$total"
            }
            val offset=if(i%7==0)start+1 else start
            val expected=if(i%3==0)total else if(i%3==1)total+1 else null
            val status=if(i%11==0)200 else 206
            val managed=DownloadResumePolicy.acceptedRange(offset,status,raw,expected,false)
            assertEquals(managed,DownloadResumePolicy.acceptedRange(offset,status,raw,expected))
            if(required){
                val native=NativeMetadataScanner.resumeRange(raw,offset,status,expected,cap)
                assertNotNull(native)
                assertEquals(managed,if(native!!.size==3)DownloadResumePolicy.Range(native[0],native[1],native[2])else null)
            }
        }
        val long="bytes "+"0".repeat(150)+"1-1/2"
        assertEquals(DownloadResumePolicy.acceptedRange(1,206,long,2,false),
            DownloadResumePolicy.acceptedRange(1,206,long,2))
        assertFalse(DownloadResumePolicy.canAppend(1,206,"bytes 1-1/2",-1))
    }

    @Test fun rangeTotalMustMatchKnownReleaseSize() {
        assertTrue(DownloadResumePolicy.canAppend(4096L, 206, "bytes 4096-8191/16384", 16384L))
        assertFalse(DownloadResumePolicy.canAppend(4096L, 206, "bytes 4096-8191/16384", 32768L))
        assertTrue(DownloadResumePolicy.shouldResetPartial(206, "bytes 4096-8191/16384", 4096L, 32768L))
    }
}
