package ai.sillygirl.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BundledSkillsTest {

    @Test
    fun shipsBrowserUserInteractionNotifyAndSkillCreator() {
        assertEquals(
            setOf("browser-use", "user-ask", "user-notify", "skill-creator", "web-remote", "dual-proxy", "vd-coordinates"),
            BundledSkills.all.map { it.id }.toSet()
        )
        BundledSkills.all.forEach { assertTrue(BundledSkills.isBundledId(it.id)) }
    }

    @Test
    fun everyBundledSkillHasValidFrontmatter() {
        for (definition in BundledSkills.all) {
            val parsed = SkillRepository.parseSkillMd(definition.content)
            assertNotNull("${definition.id} frontmatter did not parse", parsed)
            parsed!!

            assertTrue(parsed.name.isNotBlank())
            assertTrue(parsed.description.isNotBlank())
            assertTrue(parsed.body.isNotBlank())
            assertEquals(definition.version, parsed.version)
            // The prompt catalog truncates descriptions at 200 chars; keep the
            // triggering text intact.
            assertTrue(
                "${definition.id} description is too long",
                parsed.description.length <= 200
            )
        }
    }

    @Test
    fun bundledIdsAreDirectorySafe() {
        for (definition in BundledSkills.all) {
            assertTrue(
                "${definition.id} is not a safe folder name",
                definition.id.matches(Regex("[a-z0-9]+(-[a-z0-9]+)*"))
            )
            assertFalse(definition.id.startsWith("-"))
            assertFalse(definition.id.endsWith("-"))
        }
    }

    @Test
    fun browserSkillDocumentsTheBuiltInTool() {
        val body = SkillRepository.parseSkillMd(
            BundledSkills.all.first { it.id == BundledSkills.BROWSER_USE_ID }.content
        )?.body.orEmpty()

        assertTrue(body.contains("browser_use"))
        assertTrue(body.contains("navigate"))
        assertTrue(body.contains("find_elements"))
        assertTrue(body.contains("handoff_user"))
    }

    @Test
    fun userAskSkillSeparatesAskUserFromHandoff() {
        val body = SkillRepository.parseSkillMd(
            BundledSkills.all.first { it.id == BundledSkills.USER_ASK_ID }.content
        )?.body.orEmpty()

        assertTrue(body.contains("ask_user"))
        assertTrue(body.contains("handoff_user"))
        assertTrue(body.contains("pay") || body.contains("付款"))
    }

    @Test
    fun skillCreatorSkillExplainsFrontmatter() {
        val parsed = SkillRepository.parseSkillMd(
            BundledSkills.all.first { it.id == BundledSkills.SKILL_CREATOR_ID }.content
        )
        assertNotNull(parsed)
        assertTrue(parsed!!.body.contains("frontmatter"))
        assertTrue(parsed.body.contains("description"))
        assertTrue(parsed.body.contains("/var/sillygirl/skills/"))
    }

    @Test
    fun userNotifySkillCoversSkillsRemoteImSocialAndLocalNotify() {
        val body = SkillRepository.parseSkillMd(
            BundledSkills.all.first { it.id == BundledSkills.USER_NOTIFY_ID }.content
        )?.body.orEmpty()

        assertTrue(body.contains("load_skill"))
        assertTrue(body.contains("send_remote_im"))
        assertTrue(body.contains("notify_user"))
        assertTrue(body.contains("微信") || body.contains("社交"))
        assertTrue(body.contains("不要再调用 `send_remote_im`"))
    }

    @Test
    fun webRemoteSkillCoversEnableDisableFrpAndUrls() {
        val body = SkillRepository.parseSkillMd(
            BundledSkills.all.first { it.id == BundledSkills.WEB_REMOTE_ID }.content
        )?.body.orEmpty()

        assertTrue(body.contains("web_remote"))
        assertTrue(body.contains("enable_frp"))
        assertTrue(body.contains("disable_frp"))
        assertTrue(body.contains("status"))
    }

    @Test
    fun vdCoordinatesSkillCoversPixelGridAndTap() {
        val body = SkillRepository.parseSkillMd(
            BundledSkills.all.first { it.id == BundledSkills.VD_COORDINATES_ID }.content
        )?.body.orEmpty()

        assertTrue(body.contains("tap"))
        assertTrue(body.contains("虚拟桌面"))
        assertTrue(body.contains("x,y"))
        assertTrue(body.contains("center=(cx,cy)"))
    }

    @Test
    fun dualProxySkillCoversControlDebugAndLogs() {
        val body = SkillRepository.parseSkillMd(
            BundledSkills.all.first { it.id == BundledSkills.DUAL_PROXY_ID }.content
        )?.body.orEmpty()

        assertTrue(body.contains("proxy_action"))
        assertTrue(body.contains("start"))
        assertTrue(body.contains("stop"))
        assertTrue(body.contains("pause"))
        assertTrue(body.contains("enable_debug"))
        assertTrue(body.contains("get_logs"))
    }

    @Test
    fun idsAreReservedForBundledSkills() {
        assertTrue(BundledSkills.isBundledId("browser-use"))
        assertTrue(BundledSkills.isBundledId("user-ask"))
        assertTrue(BundledSkills.isBundledId("user-notify"))
        assertTrue(BundledSkills.isBundledId("skill-creator"))
        assertTrue(BundledSkills.isBundledId("web-remote"))
        assertTrue(BundledSkills.isBundledId("dual-proxy"))
        assertTrue(BundledSkills.isBundledId("vd-coordinates"))
        assertFalse(BundledSkills.isBundledId("my-skill"))
    }
}
