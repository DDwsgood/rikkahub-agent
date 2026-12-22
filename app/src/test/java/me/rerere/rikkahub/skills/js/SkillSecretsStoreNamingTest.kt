package me.rerere.rikkahub.skills.js

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * Key scheme of [SkillSecretsStore]. Expectations are literal strings: they are what installed
 * versions already have on disk, so a changed scheme must fail here. Encryption needs the
 * Android keystore and is not covered.
 */
class SkillSecretsStoreNamingTest {

    @Test fun `key shapes match what is already stored on devices`() {
        assertEquals("skill_secret_my-skill__api_key", SkillSecretKeys.secret("my-skill", "api_key"))
        assertEquals("skill_iv_my-skill__api_key", SkillSecretKeys.iv("my-skill", "api_key"))
        assertEquals("skill_secret_iv_my-skill__api_key", SkillSecretKeys.legacyIv("my-skill", "api_key"))
    }

    @Test fun `single underscore in a skill name does not collide with the separator`() {
        assertNotEquals(SkillSecretKeys.secret("api_key", "x"), SkillSecretKeys.secret("api", "key_x"))
    }

    @Test fun `current and legacy records of several skills are listed together`() {
        val stored = setOf(
            "skill_secret_weather__owm_key", "skill_iv_weather__owm_key",
            "skill_secret_wiki__token", "skill_secret_iv_wiki__token",
            "skill_secret_iv_foo__apikey", "skill_iv_iv_foo__apikey",
            "skill_secret_iv_old__pin", "skill_secret_iv_iv_old__pin",
            "unrelated",
        )
        assertEquals(
            setOf("weather" to "owm_key", "wiki" to "token", "iv_foo" to "apikey", "iv_old" to "pin"),
            SkillSecretKeys.storedSecrets(stored).toSet(),
        )
        assertEquals(4, SkillSecretKeys.storedSecrets(stored).size)
    }

    @Test fun `malformed keys are not listed`() {
        assertEquals(
            emptyList<Pair<String, String>>(),
            SkillSecretKeys.storedSecrets(setOf("skill_secret_noseparator", "skill_secret___name", "skill_iv_a__b")),
        )
    }

    @Test fun `uninstalling a skill removes all of its keys and no others`() {
        val own = setOf("skill_secret_foo__a", "skill_iv_foo__a", "skill_secret_foo__b", "skill_secret_iv_foo__b")
        val others = setOf(
            "skill_secret_foobar__a", "skill_iv_foobar__a", "skill_secret_bar__a",
            "skill_secret_iv_foo__apikey", "skill_iv_iv_foo__apikey",
        )
        assertEquals(own, SkillSecretKeys.keysOfSkill(own + others, "foo").toSet())
    }
}
