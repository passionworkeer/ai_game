package com.aiyougame.companion.memory

import org.json.JSONArray
import org.json.JSONException
import javax.inject.Inject

data class ProfileExtraction(
    val nickname: String? = null,
    val likes: String? = null,
    val dislikes: String? = null,
    val mood: String? = null,
    val keyEvent: KeyEventData? = null,
)

data class KeyEventData(
    val summary: String,
    val category: String,
    val importance: Int,
)

class ProfileExtractor @Inject constructor() {

    // Require an explicit introduction. A reference to a pet or a nickname
    // inside an unrelated sentence must not permanently rename the user.
    private val nicknamePattern = Regex(
        """(?:叫我|名字是|我叫|喊我)\s*([\u4e00-\u9fa5a-zA-Z0-9]{2,10}?)(?:宝|贝|猪|狗|猫)?(?=$|[，,。！？\s])"""
    )
    private val preference = Regex(
        """(不喜欢|不爱|讨厌|厌恶|喜欢|最爱|爱(?=[吃喝玩听看]))(?:吃|喝|玩|听|看)?\s*([\u4e00-\u9fa5a-zA-Z0-9]+)"""
    )
    private val negative = setOf("不喜欢", "不爱", "讨厌", "厌恶")
    private val clauses = Regex("""[，。！？；;!\n]""")
    // longest-key first so compound phrases are matched before single chars
    private val moodMap: List<Pair<String, String>> = listOf(
        "不开心" to "sad",
        "不高兴" to "sad",
        "心情不好" to "sad",
        "压力大" to "stressed",
        "烦死了" to "stressed",
        "超好"   to "happy",
        "心情好" to "happy",
        "开心"   to "happy",
        "高兴"   to "happy",
        "快乐"   to "happy",
        "难过"   to "sad",
        "伤心"   to "sad",
        "郁闷"   to "sad",
        "生气"   to "angry",
        "愤怒"   to "angry",
        "累"     to "stressed",
    )
    // birthday: two patterns - one with date number, one for bare "生日"
    private val birthdayPattern = Regex(
        """生日[的说是在,，\s]*([0-9零一二三四五六七八九十]{1,10}(?:月[0-9零一二三四五六七八九十]{1,3}[日号]?|[月日号]))"""
    )
    private val birthdayBarePattern = Regex("""生日""")
    private val promisePattern  = Regex("""(?:约好|约定|说好|定好|安排好)([^\n，。！？]{2,20})""")
    private val activityPattern  = Regex("""(?:昨天|前天|上周).{0,5}?(?:看|去|吃|玩).{0,15}?([^\n，。！？]{2,20})""")

    fun parseJsonArray(json: String): List<String> = try {
        val array = JSONArray(json)
        (0 until array.length()).mapNotNull { index ->
            (array.opt(index) as? String)?.takeIf { it.isNotBlank() }
        }
    } catch (_: JSONException) {
        emptyList()
    }

    fun extract(text: String): ProfileExtraction {
        val nickname = nicknamePattern.find(text)?.groupValues?.get(1)
        val likeItems = linkedSetOf<String>()
        val dislikeItems = linkedSetOf<String>()
        for (clause in text.split(clauses)) {
            var previous: MutableSet<String>? = null
            for (part in clause.split(',', '、')) {
                val match = preference.find(part)
                if (match != null) {
                    previous = if (match.groupValues[1] in negative) dislikeItems else likeItems
                    previous.add(match.groupValues[2])
                } else {
                    val item = part.trim()
                    if (item.isNotBlank() && item.all(Char::isLetterOrDigit)) previous?.add(item)
                }
            }
        }

        // ── mood ───────────────────────────────────────────────────────────────
        var mood: String? = null
        for ((keyword, value) in moodMap) {
            if (text.contains(keyword)) { mood = value; break }
        }

        // ── keyEvent ───────────────────────────────────────────────────────────
        var keyEvent: KeyEventData? = null
        // Try birthday with date first, then fall back to bare "生日"
        birthdayPattern.find(text)?.let { m ->
            keyEvent = KeyEventData("生日${m.groupValues[1]}", "birthday", 5)
        }
        if (keyEvent == null && birthdayBarePattern.containsMatchIn(text)) {
            keyEvent = KeyEventData("生日", "birthday", 5)
        }
        if (keyEvent == null) {
            promisePattern.find(text)?.let { m ->
                keyEvent = KeyEventData("约${m.groupValues[1].take(10)}", "promise", 3)
            }
        }
        if (keyEvent == null) {
            activityPattern.find(text)?.let { m ->
                keyEvent = KeyEventData(m.groupValues[1].take(10), "activity", 2)
            }
        }

        val likesJson = likeItems.takeIf { it.isNotEmpty() }?.let { JSONArray(it).toString() }
        val dislikesJson = dislikeItems.takeIf { it.isNotEmpty() }?.let { JSONArray(it).toString() }

        return ProfileExtraction(
            nickname = nickname,
            likes = likesJson,
            dislikes = dislikesJson,
            mood = mood,
            keyEvent = keyEvent,
        )
    }
}
