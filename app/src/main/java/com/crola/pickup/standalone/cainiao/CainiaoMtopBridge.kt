package com.crola.pickup.standalone.cainiao

import android.content.Context
import android.content.Intent
import com.crola.pickup.model.Apps
import com.crola.pickup.store.PickupDb
import org.json.JSONObject
import java.util.UUID

/**
 * Module-app side of the in-app Cainiao MTOP broker.
 *
 * The Cainiao process (CainiaoHooks) registers an exported BroadcastReceiver for
 * com.crola.pickup.action.CAINIAO_MTOP_REQ that calls the app's own Mtop SDK —
 * that is the only path with a real MTOP session, so NEED_SESSION APIs
 * (nbpickup.identitycode.get.cn / phone.pickup.*) answer SUCCESS instead of
 * FAIL_SYS_SESSION_EXPIRED. The hooked app writes the result to config
 * "cainiao_mtop_result" as "<id>|via=... ret=... msg=... data=<json>".
 *
 * The Cainiao app must be alive for its dynamically registered receiver to get
 * the broadcast; if it is not, request() just times out and returns null.
 */
object CainiaoMtopBridge {
    const val ACTION = "io.github.ldxm666.parceldock.action.CAINIAO_MTOP_REQ"
    const val PKG = "com.cainiao.wireless"
    const val RESULT_KEY = "cainiao_mtop_result"

    data class Reply(
        val id: String,
        val via: String,
        val ret: String,
        val msg: String,
        val data: JSONObject?,
        val raw: String,
    ) {
        val ok: Boolean get() = ret == "SUCCESS"
    }

    /**
     * Sends one MTOP request through the Cainiao process and waits for its result.
     * Blocking up to [timeoutMs]; call from an IO thread.
     */
    fun request(
        ctx: Context,
        api: String,
        data: JSONObject = JSONObject(),
        version: String = "1.0",
        needSession: Boolean = true,
        timeoutMs: Long = 25_000L,
    ): Reply? {
        val id = UUID.randomUUID().toString().take(8)
        val intent = Intent(ACTION)
            .setPackage(PKG)
            .putExtra("id", id)
            .putExtra("api", api)
            .putExtra("v", version)
            .putExtra("data", data.toString())
            .putExtra("needSession", needSession)
        try {
            ctx.sendBroadcast(intent)
        } catch (_: Throwable) {
            return null
        }
        val db = PickupDb.get(ctx)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val raw = db.getConfig(RESULT_KEY)
            if (raw.isNotEmpty()) {
                val i = raw.indexOf('|')
                if (i > 0 && raw.substring(0, i) == id) {
                    return parse(id, raw.substring(i + 1))
                }
            }
            try {
                Thread.sleep(300)
            } catch (_: InterruptedException) {
                return null
            }
        }
        return null
    }

    private fun parse(id: String, body: String): Reply {
        // "<via> ret=<code> msg=<text> data=<json>"
        var via = ""
        var ret = ""
        var msg = ""
        var data: JSONObject? = null
        val rest = body.trim()
        val viaIdx = rest.indexOf(" ret=")
        val afterVia = if (rest.startsWith("via=")) rest.substring(4) else rest
        val viaEnd = afterVia.indexOf(' ')
        if (viaEnd > 0) via = afterVia.substring(0, viaEnd)
        val retStart = afterVia.indexOf("ret=")
        if (retStart >= 0) {
            val retEnd = afterVia.indexOf(' ', retStart)
            ret = if (retEnd > 0) afterVia.substring(retStart + 4, retEnd) else afterVia.substring(retStart + 4)
        }
        val msgStart = afterVia.indexOf("msg=")
        if (msgStart >= 0) {
            val dataIdx = afterVia.indexOf(" data=", msgStart)
            msg = if (dataIdx > 0) afterVia.substring(msgStart + 4, dataIdx) else afterVia.substring(msgStart + 4)
        }
        val dataStart = afterVia.indexOf("data=")
        if (dataStart >= 0) {
            val json = afterVia.substring(dataStart + 5).trim()
            try {
                data = JSONObject(json)
            } catch (_: Throwable) {
                data = null
            }
        }
        return Reply(id = id, via = via, ret = ret, msg = msg, data = data, raw = body)
    }

    /**
     * Fetches the user's 出库码 / 身份码 (Cainiao identity code, shown at the station).
     * Only the current, validated response is returned.
     */
    fun fetchIdentityCode(ctx: Context, timeoutMs: Long = 25_000L): Reply? {
        val out = CainiaoOutbound.fetchIdentityCode(
            ctx = ctx,
            allowBrokerFallback = true,
            brokerTimeoutMs = timeoutMs,
        )
        return if (out.ok && out.code.isNotEmpty()) {
            Reply(
                id = "standalone",
                via = out.source,
                ret = "SUCCESS",
                msg = "",
                data = JSONObject().put(
                    "model",
                    JSONObject()
                        .put("identityCode", out.code)
                        .put("expireTime", out.expireAtMs),
                ),
                raw = "via=${out.source} ret=SUCCESS",
            )
        } else if (out.error.isNotEmpty()) {
            Reply(
                id = "standalone",
                via = "standalone",
                ret = "FAIL",
                msg = out.error,
                data = null,
                raw = "via=standalone ret=FAIL msg=${out.error}",
            )
        } else {
            null
        }
    }

    /** Direct in-app MTOP broker fallback (`mtop.cainiao.nbpickup.identitycode.get.cn`). */
    fun fetchIdentityCodeViaBroker(ctx: Context, timeoutMs: Long = 10_000L): Reply? {
        val data = JSONObject().apply {
            put("appName", "GUOGUO")
            put("verifyVersion", "V2")
        }
        return request(ctx, "mtop.cainiao.nbpickup.identitycode.get.cn", data, timeoutMs = timeoutMs)
    }

    /**
     * Opportunistically caches Cainiao's offline TOTP seed while the Cainiao App is awake, so
     * ParcelDock can afterwards mint the outbound code itself with no Cainiao process at all.
     *
     * The broker reply carries no account identifier, so the seed is only bound when ParcelDock
     * holds exactly one Cainiao account; with several accounts the seed is dropped rather than
     * risk minting another account's code. This is a bonus path — the `MtopResponse` hook already
     * captures the same response with a verified `Login.getUserId`.
     */
    fun tryCacheOfflineSeedViaBroker(ctx: Context, timeoutMs: Long = 2_500L): Boolean {
        val db = PickupDb.get(ctx)
        val creds = db.credentials(Apps.CAINIAO)
        if (creds.size != 1) return false
        val requestedCodeType = "B"
        val data = JSONObject().apply {
            put("codeType", requestedCodeType)
            put("channel", "GUOGUO")
            put("verifyVersion", "V2")
        }
        val r = request(ctx, "mtop.cainiao.nbpickup.native.identitycode.get.cn", data, timeoutMs = timeoutMs)
            ?: return false
        if (!r.ok) return false
        val model = r.data?.optJSONObject("model") ?: return false
        val seed = CainiaoTotpGenerator.OfflineSeed.fromApiModel(
            model = model,
            explicitCodeType = requestedCodeType,
        ) ?: return false
        if (!seed.isStationUsable()) return false
        db.setConfig(CainiaoOutbound.CONFIG_TOTP_SEED, seed.toJson())
        db.setConfig(CainiaoOutbound.CONFIG_TOTP_SEED_UID, creds.single().uid.removePrefix("cn:"))
        return true
    }

    /** Fetches pickup codes for the phone number bound to this account at one station. */
    fun fetchPhonePickupCode(
        ctx: Context,
        stationId: String,
        stationType: String,
        source: Long = 0L,
        timeoutMs: Long = 25_000L,
    ): Reply? {
        val data = JSONObject().apply {
            put("stationId", stationId)
            put("stationType", stationType)
            put("source", source)
        }
        val r = request(ctx, "mtop.cainiao.nbpickup.phone.pickup.code.get.cn", data, timeoutMs = timeoutMs) ?: return null
        if (r.ok) {
            val db = PickupDb.get(ctx)
            db.setConfig("cainiao_phone_pickup_code", r.data?.toString().orEmpty())
        }
        return r
    }

    /** Fetches one package in a station (response contains packageInfoDTO.pickupCode). */
    fun fetchStationPackage(
        ctx: Context,
        stationId: String,
        stationType: String,
        mailNo: String,
        extMap: String = "",
        timeoutMs: Long = 25_000L,
    ): Reply? {
        val data = JSONObject().apply {
            put("stationId", stationId)
            put("stationType", stationType)
            put("mailNo", mailNo)
            if (extMap.isNotEmpty()) put("extMap", extMap)
        }
        return request(ctx, "mtop.cainiao.nbpickup.phone.pickup.package.get.cn", data, timeoutMs = timeoutMs)
    }

    data class CainiaoBoundMobile(
        val id: String,
        val maskedPhone: String,
        val alias: String = "",
        val isPrimary: Boolean = false,
        val removable: Boolean = false,
    )

    data class BoundMobileResult(
        val ok: Boolean,
        val list: List<CainiaoBoundMobile> = emptyList(),
        val viaBroker: Boolean = false,
        val hint: String = "",
    )

    /**
     * Queries bound self/family pickup phone numbers directly via saved Taobao/Cainiao H5 login
     * (`mtop.cainiao.guoguouser.mobile.self` + `mtop.cainiao.guoguouser.relation.info.list3`)
     * without requiring the Cainiao App in background; falls back to the in-app broker if needed.
     */
    fun fetchBoundMobiles(ctx: Context, timeoutMs: Long = 4_000L): BoundMobileResult {
        val items = LinkedHashMap<String, CainiaoBoundMobile>()
        val db = PickupDb.get(ctx)
        var syncedOnline = false

        // 1. Primary path: direct H5 query via saved Taobao/Cainiao login cookies.
        for (row in db.credentials("cainiao").sortedByDescending { it.updatedAt }) {
            val cookies = CainiaoCredential.parse(row.token)
            val auth = TaobaoAuth.from(cookies)
            if (!auth.hasLogin) continue
            val client = MtopClient(auth.cookieHeader)
            val selfRes = runCatching {
                client.call("mtop.cainiao.guoguouser.mobile.self", "1.0", JSONObject())
            }.getOrNull()
            if (selfRes != null && selfRes.ok) {
                syncedOnline = true
                extractMobiles(selfRes.json?.optJSONObject("data"), defaultPrimary = true, removable = false, out = items)
            }
            val relRes = runCatching {
                client.call("mtop.cainiao.guoguouser.relation.info.list3", "1.0", JSONObject())
            }.getOrNull()
            if (relRes != null && relRes.ok) {
                syncedOnline = true
                extractMobiles(relRes.json?.optJSONObject("data"), defaultPrimary = false, removable = true, out = items)
            }
            if (syncedOnline) break
        }

        // 2. Fallback path: in-app Cainiao MTOP broker when H5 login state isn't available.
        var brokerReplied = false
        if (!syncedOnline) {
            val selfReply = request(ctx, "mtop.cainiao.guoguouser.mobile.self.cn", JSONObject(), timeoutMs = timeoutMs)
            if (selfReply != null) {
                brokerReplied = true
                if (selfReply.ok && selfReply.data != null) {
                    extractMobiles(selfReply.data, defaultPrimary = true, removable = false, out = items)
                }
            }
            if (brokerReplied) {
                val relReply = request(ctx, "mtop.cainiao.guoguouser.relation.info.list4.cn", JSONObject(), timeoutMs = timeoutMs)
                if (relReply != null && relReply.ok && relReply.data != null) {
                    extractMobiles(relReply.data, defaultPrimary = false, removable = true, out = items)
                }
            }
        }

        // 3. Always include the logged-in Cainiao account's known login phone as fallback.
        for (acc in db.accounts().filter { it.app == "cainiao" && it.phone.isNotBlank() }) {
            val key = acc.phone.filter { it.isDigit() }.takeLast(4).ifEmpty { acc.phone }
            if (!items.containsKey(key)) {
                items[key] = CainiaoBoundMobile(
                    id = acc.phone,
                    maskedPhone = maskPhone(acc.phone),
                    alias = acc.label.ifEmpty { "登录号码" },
                    isPrimary = true,
                    removable = false,
                )
            }
        }
        val hint = when {
            syncedOnline || brokerReplied -> ""
            else -> "请先在「我的 → 菜鸟登录」完成登录，即可直接同步全部绑定手机号"
        }
        return BoundMobileResult(
            ok = items.isNotEmpty() || syncedOnline || brokerReplied,
            list = items.values.toList(),
            viaBroker = syncedOnline || brokerReplied,
            hint = hint,
        )
    }

    /** Sends SMS code via Cainiao MTOP broker to bind an additional pickup phone number. */
    fun sendBindMobileSms(ctx: Context, phone: String, timeoutMs: Long = 10_000L): Pair<Boolean, String> {
        val digits = phone.filter { it.isDigit() }
        if (digits.length != 11) return false to "请输入 11 位手机号"
        val body = JSONObject().apply {
            put("mobile", digits)
            put("bizType", "BIND_USUAL_MOBILE")
        }
        val r = request(ctx, "mtop.cainiao.guoguouser.mobile.sendsmscheckbytype.cn", body, timeoutMs = timeoutMs)
            ?: return false to "菜鸟 App 未在后台运行，请先打开菜鸟 App 后重试"
        return if (r.ok) true to "验证码已发送" else false to (r.msg.ifEmpty { r.ret }.ifEmpty { "发送失败" })
    }

    /** Adds an additional pickup phone number in Cainiao via MTOP broker. */
    fun addBoundMobile(ctx: Context, phone: String, smsCode: String, alias: String = "", timeoutMs: Long = 10_000L): Pair<Boolean, String> {
        val digits = phone.filter { it.isDigit() }
        val code = smsCode.filter { it.isDigit() }
        if (digits.length != 11) return false to "请输入 11 位手机号"
        if (code.length < 4) return false to "请输入验证码"
        val body = JSONObject().apply {
            put("mobile", digits)
            put("smsCode", code)
            if (alias.trim().isNotEmpty()) put("remark", alias.trim().take(8))
        }
        val r = request(ctx, "mtop.cainiao.guoguouser.usualmobile.add.cn", body, timeoutMs = timeoutMs)
            ?: return false to "菜鸟 App 未在后台运行，请先打开菜鸟 App 后重试"
        return if (r.ok) true to "绑定成功" else false to (r.msg.ifEmpty { r.ret }.ifEmpty { "绑定失败" })
    }

    /** Removes a bound usual/secondary phone number in Cainiao via MTOP broker. */
    fun deleteBoundMobile(ctx: Context, mobileOrId: String, timeoutMs: Long = 10_000L): Pair<Boolean, String> {
        val body = JSONObject().apply {
            put("mobile", mobileOrId)
            put("mobileId", mobileOrId)
        }
        val r = request(ctx, "mtop.cainiao.guoguouser.usualmobile.del.cn", body, timeoutMs = timeoutMs)
            ?: return false to "菜鸟 App 未在后台运行，请先打开菜鸟 App 后重试"
        return if (r.ok) true to "已解绑" else false to (r.msg.ifEmpty { r.ret }.ifEmpty { "解绑失败" })
    }

    private fun maskPhone(raw: String): String {
        val trimmed = raw.trim()
        val digits = trimmed.filter { it.isDigit() }
        return if (digits.length == 11 && trimmed.all { it.isDigit() || it == ' ' || it == '-' }) {
            "${digits.substring(0, 3)}****${digits.substring(7)}"
        } else {
            trimmed
        }
    }

    private fun extractMobiles(
        node: Any?,
        defaultPrimary: Boolean,
        removable: Boolean,
        out: LinkedHashMap<String, CainiaoBoundMobile>,
    ) {
        when (node) {
            is JSONObject -> {
                val phone = listOf("mobile", "userMobile", "maskMobile", "maskedMobile", "phone", "displayMobile", "mobileNo")
                    .firstNotNullOfOrNull { k -> node.optString(k).trim().takeIf { it.length >= 7 && it != "null" } }
                if (phone != null) {
                    val key = phone.filter { it.isDigit() }.takeLast(4).ifEmpty { phone }
                    val alias = listOf("remark", "tip", "userNick", "nick", "relUserRemark", "alias", "tagName")
                        .firstNotNullOfOrNull { k -> node.optString(k).trim().takeIf { it.isNotEmpty() && it != "null" } }
                        .orEmpty()
                    val id = node.optString("id").ifEmpty { node.optString("mobileId").ifEmpty { phone } }
                    val primary = defaultPrimary || node.optBoolean("isSelf", false) ||
                        node.optBoolean("primary", false) || node.optInt("rType", 0) == 1
                    val existing = out[key]
                    if (existing == null || (!existing.isPrimary && primary)) {
                        out[key] = CainiaoBoundMobile(
                            id = id,
                            maskedPhone = maskPhone(phone),
                            alias = alias.ifEmpty { existing?.alias.orEmpty() },
                            isPrimary = primary,
                            removable = removable && !primary,
                        )
                    } else if (existing.alias.isEmpty() && alias.isNotEmpty()) {
                        out[key] = existing.copy(alias = alias)
                    }
                }
                val keys = node.keys()
                while (keys.hasNext()) {
                    val v = node.opt(keys.next())
                    if (v is JSONObject || v is org.json.JSONArray) extractMobiles(v, defaultPrimary, removable, out)
                }
            }
            is org.json.JSONArray -> {
                for (i in 0 until node.length()) extractMobiles(node.opt(i), defaultPrimary, removable, out)
            }
        }
    }
}
