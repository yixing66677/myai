package com.example.myai.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class AttachmentJsonTest {
    @Test fun 渲染版本号随会话保存() {
        val att = Attachment(fileName = "t.ppt", renderVersion = 2)
        val restored = Attachment.fromJson(att.toJson())
        assertEquals(2, restored.renderVersion)
    }

    @Test fun 旧附件默认版本为零() {
        val restored = Attachment.fromJson(JSONObject().put("FileName", "t.ppt"))
        assertEquals(0, restored.renderVersion)
    }
}
