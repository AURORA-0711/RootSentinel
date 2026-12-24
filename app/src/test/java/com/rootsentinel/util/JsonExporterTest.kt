package com.rootsentinel.util

import com.rootsentinel.engine.DetectorEngine
import com.rootsentinel.model.Category
import com.rootsentinel.model.Confidence
import com.rootsentinel.model.DeviceProfile
import com.rootsentinel.model.Evidence
import com.rootsentinel.model.ScoringModel
import com.rootsentinel.model.Severity
import com.rootsentinel.model.Verdict
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class JsonExporterTest {

    private fun evidence(id: String, group: String) = Evidence(
        id = id,
        category = Category.ARTIFACT,
        severity = Severity.HIGH,
        confidence = Confidence.HIGH,
        verdict = Verdict.HIT,
        title = id,
        sourceGroup = group,
    )

    @Test
    fun sourceGroupIsExportedForGroupedScoringRecheck() {
        val items = listOf(
            evidence("A.DATA_ADB", "fs:/data/adb"),
            evidence("A.MODULES_DIR", "fs:/data/adb"),
            evidence("A.SOLO", ""),
        )
        val profile = DeviceProfile()
        val result = DetectorEngine.Result(
            items = items,
            profile = profile,
            score = ScoringModel.score(items, emptyList(), profile),
            nativeError = null,
            elapsedMs = 1,
        )

        val exported = JSONObject(JsonExporter.toJsonString(result))
            .getJSONArray("items")

        assertEquals(3, exported.length())
        assertEquals("fs:/data/adb", exported.getJSONObject(0).getString("sourceGroup"))
        assertEquals("fs:/data/adb", exported.getJSONObject(1).getString("sourceGroup"))
        // 空串 = 独立来源，必须显式导出，不能与旧版缺字段混淆
        assertTrue(exported.getJSONObject(2).has("sourceGroup"))
        assertEquals("", exported.getJSONObject(2).getString("sourceGroup"))
    }
}
