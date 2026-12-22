package com.crola.pickup.standalone.pdd

import android.content.Context
import com.crola.pickup.store.PickupDb
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Standalone PDD phone + SMS login (experimental).
 *
 * Protocol sources: recon/pdd_standalone.md §1.2/§1.3.
 *   POST /api/sigerus/mobile/code/request  {mobile, device_id, fuzzy_mobile, ...}
 *   POST /api/sigerus/login_mobile         {mobile, code, login_app_id=5,
 *                                           is_force_login_slave_account=false,
 *                                           support_enhance_type=3}
 *
 * Both endpoints are in PDD's anti_token_list_new and API-signature lists; this
 * class signs them with PddSigner (long anti-token + x-p-t/x-p1).
 *
 * It never sends an SMS on its own; the user must enter their own phone and the
 * code they receive. On success login() writes:
 *   credentials(app="pdd", uid, access_token, kind="login")
 *   accounts(app="pdd", uid, label="手机尾号xxxx" or nickname, phone)
 */
object PddLogin {
    private const val SMS_PATH = "/api/sigerus/mobile/code/request"
    private const val LOGIN_PATH = "/api/sigerus/login_mobile"
    private const val LOGIN_APP_ID = 5 // LoginInfo.LoginType.Phone.app_id (classes2.dex)
    private const val SUPPORT_ENHANCE_TYPE = 3

    data class SmsResult(
        val ok: Boolean,
        val ret: Int,
        val msg: String,
        val raw: String,
        val httpCode: Int = 0,
        val mobileId: String? = null,
        val verifyAuthToken: String? = null,
    )

    data class LoginResult(
        val ok: Boolean,
        val ret: Int,
        val msg: String,
        val uid: String?,
        val accessToken: String?,
        val raw: String,
        val httpCode: Int = 0,
        val uin: String? = null,
        val verifyAuthToken: String? = null,
    )

    fun isPhoneValid(phone: String): Boolean =
        phone.length == 11 && phone.startsWith("1") && phone.all { it.isDigit() }

    private fun md5Hex(s: String): String = try {
        val d = MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
        d.joinToString("") { "%02x".format(it) }
    } catch (_: Throwable) {
        s
    }

    private fun field(json: JSONObject?, key: String): String {
        val top = json?.optString(key).orEmpty()
        if (top.isNotEmpty() && top != "null") return top
        val nested = json?.optJSONObject("result")?.optString(key).orEmpty()
        return if (nested == "null") "" else nested
    }

    private fun apiErrorCode(json: JSONObject?): Int {
        if (json == null) return 0
        if (json.has("error_code")) return json.optInt("error_code", 0)
        if (json.has("ret")) return json.optInt("ret", 0)
        return 0
    }

    private fun apiMessage(json: JSONObject?, text: String): String {
        val top = json?.optString("error_msg").orEmpty()
        if (top.isNotEmpty() && top != "null") return top
        val msg = json?.optString("msg").orEmpty()
        if (msg.isNotEmpty() && msg != "null") return msg
        val nested = json?.optJSONObject("result")?.optString("error_msg").orEmpty()
        if (nested.isNotEmpty() && nested != "null") return nested
        return text.take(300)
    }

    private fun verifyToken(json: JSONObject?): String? {
        val top = json?.optString("verify_auth_token").orEmpty()
        if (top.isNotEmpty() && top != "null") return top
        val nested = json?.optJSONObject("result")?.optString("verify_auth_token").orEmpty()
        return if (nested.isNotEmpty() && nested != "null") nested else null
    }

    private fun signNote(res: PddSigner.HttpResult): String =
        if (res.signCode != 0) "sdr 失败 code=${res.signCode} ${res.signError}; " else ""

    fun requestSmsCode(ctx: Context, phone: String): SmsResult {
        val p = phone.trim()
        if (!isPhoneValid(p)) {
            return SmsResult(false, 40035, "请输入正确的手机号码", "", 0)
        }
        val body = JSONObject().apply {
            put("mobile", p)
            // Real PDD: MD5Utils.digest(gc2.c.D(ctx, "com.xunmeng.pinduoduo.login.mvp.LoginPresenter")).
            // Use the hook-captured value; fall back to MD5(androidId) if not captured yet.
            put("device_id", PddSigner.deviceId(ctx).ifEmpty { md5Hex(PddSigner.androidId(ctx)) })
            put("fuzzy_mobile", p.substring(0, 3) + "****" + p.substring(7))
            // sp1.q.m1 only puts request_times/send_voice_code when this.D is true, and only
            // puts ticket/verify_code/sign/touchevent when non-empty; omit all of them.
            val te = PddSigner.touchEvent()
            if (te.isNotEmpty()) put("touchevent", te)
        }
        return try {
            val res = PddSigner.postJson(
                ctx, SMS_PATH, body,
                accessToken = PddSigner.configValue(ctx, "pdd_access_token"), longAntiToken = true,
            )
            val code = apiErrorCode(res.json)
            val success = res.code in 200..399 &&
                (res.json?.optBoolean("success", code == 0) ?: false) &&
                code == 0
            var msg = if (success) "验证码已发送" else apiMessage(res.json, res.text)
            if (code == 54001) msg = "需人验(54001)：$msg"
            SmsResult(
                ok = success && res.signCode == 0,
                ret = code,
                msg = signNote(res) + msg,
                raw = res.text.take(4000),
                httpCode = res.code,
                mobileId = field(res.json, "mobile_id").takeIf { it.isNotEmpty() },
                verifyAuthToken = verifyToken(res.json),
            )
        } catch (t: Throwable) {
            SmsResult(false, -1, "异常 ${t.javaClass.simpleName}: ${t.message}", "", -1)
        }
    }

    fun login(ctx: Context, phone: String, code: String): LoginResult {
        val p = phone.trim()
        val c = code.trim()
        if (!isPhoneValid(p)) {
            return LoginResult(false, 40035, "请输入正确的手机号码", null, null, "", 0)
        }
        if (c.isEmpty()) {
            return LoginResult(false, 40012, "请输入短信验证码", null, null, "", 0)
        }
        val body = JSONObject().apply {
            put("mobile", p)
            put("code", c)
            put("login_app_id", LOGIN_APP_ID)
            put("is_force_login_slave_account", false)
            put("support_enhance_type", SUPPORT_ENHANCE_TYPE)
        }
        return try {
            val res = PddSigner.postJson(
                ctx, LOGIN_PATH, body,
                accessToken = PddSigner.configValue(ctx, "pdd_access_token"), longAntiToken = true,
            )
            val code = apiErrorCode(res.json)
            val success = res.code in 200..399 &&
                (res.json?.optBoolean("success", code == 0) ?: false) &&
                code == 0
            if (!success || res.signCode != 0) {
                var msg = if (!success) apiMessage(res.json, res.text) else "sdr 失败"
                if (code == 54001) msg = "需人验(54001)：$msg"
                return LoginResult(
                    false, code, signNote(res) + msg,
                    null, null, res.text.take(4000), res.code, null, verifyToken(res.json),
                )
            }
            val accessToken = field(res.json, "access_token")
            val uid = field(res.json, "uid")
            val uin = field(res.json, "uin")
            if (accessToken.isEmpty() || uid.isEmpty()) {
                return LoginResult(
                    false, -3, "登录响应缺少 access_token/uid",
                    null, null, res.text.take(4000), res.code,
                    uin.ifEmpty { null }, verifyToken(res.json),
                )
            }
            val now = System.currentTimeMillis()
            val nickname = field(res.json, "nickname").ifEmpty { field(res.json, "nick_name") }
            val label = nickname.ifEmpty { "手机尾号" + p.takeLast(4) }
            val db = PickupDb.get(ctx)
            db.upsertCredential(PddStandalone.APP, uid, accessToken, "login", now)
            db.upsertAccount(PddStandalone.APP, uid, label, p, now)
            LoginResult(
                true, 0, "登录成功", uid, accessToken,
                res.text.take(4000), res.code, uin.ifEmpty { null }, verifyToken(res.json),
            )
        } catch (t: Throwable) {
            LoginResult(false, -1, "异常 ${t.javaClass.simpleName}: ${t.message}", null, null, "", -1)
        }
    }
}
