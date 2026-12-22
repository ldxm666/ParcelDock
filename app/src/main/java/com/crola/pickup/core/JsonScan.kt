package com.crola.pickup.core

import com.crola.pickup.model.AccountInfo
import com.crola.pickup.model.Parcel
import org.json.JSONArray
import org.json.JSONObject

/**
 * Version-agnostic JSON walker. The two target apps are heavily obfuscated and change
 * shape between releases, so the first version keys off semantic field names and
 * pickup-code value patterns instead of hard-coded model classes.
 *
 * Everything here runs inside the hooked target process: keep it cheap and exception-safe.
 */
object JsonScan {

    data class Findings(
        val accounts: List<AccountInfo>,
        val parcels: List<Parcel>,
    ) {
        val isEmpty: Boolean get() = accounts.isEmpty() && parcels.isEmpty()
    }

    private val UID_KEYS = setOf(
        "uid", "userid", "pdduserid", "uin", "accountid", "memberid", "openid",
        "useridstr", "passid", "uidstr", "useruin", "pdduid",
    )
    private val NICK_KEYS = setOf(
        "nickname", "nick", "nicknamestr", "displayname", "username", "uname",
        "usernickname", "nicknameval", "usernick",
    )
    private val ACCOUNT_PHONE_KEYS = setOf(
        "mobile", "userphone", "bindmobile", "bindphone", "maskedmobile",
        "maskedphone", "mobilemask", "phonemask",
    )
    private val PHONE_KEYS = setOf(
        "mobile", "phone", "userphone", "bindmobile", "bindphone", "maskedmobile",
        "maskedphone", "mobilemask", "phonemask", "tel", "telephone",
        "receiverphone", "receivermobile", "phonetail", "phonesuffix", "mobiletail",
        "virtualnumber", "contactphone", "virtualphone", "pickupmobile",
    )
    private val PICKUP_KEYS = setOf(
        "pickupcode", "pickcode", "takecode", "collectcode", "pickupnumber",
        "pickupcodenumber", "pickupcodestr", "pickupcodevalue", "pickupkey",
        "pickupnum", "pickupnumstr", "pickupcodetext", "takecodestr", "takecodenum",
        "verifycode",
    )
    private val PICKUP_CHILD_CODE_KEYS = setOf("code", "value", "text", "pickupcode", "codestr", "codeno")
    /**
     * 1D handover/outbound barcode (used to take the parcel away) — NOT the numeric
     * pickup code (which is only used to locate the parcel on the shelf).
     * When the app sends no dedicated barcode string, the UI falls back to trackingNo.
     */
    private val BARCODE_KEYS = setOf(
        "barcode", "barcodevalue", "barcodecontent", "scancodedisplay",
        "outboundbarcode", "expressbarcode", "waybillbarcode", "takebarcode",
        "pickupbarcode", "pickupcodebarcode", "handovercode", "outcode",
    )
    private val TRACKING_KEYS = setOf(
        "trackingnumber", "trackingno", "waybillno", "waybillcode", "waybillnumber",
        "mailno", "mailnostr", "cnmailno", "expressno", "expressnumber", "expresscode",
        "expressbillno", "billcode", "billno", "orderwaybillno",
    )
    private val STATION_KEYS = setOf(
        "pickupstationname", "pickupstation", "pickuppointname", "pickuppoint",
        "stationname", "sitename", "storename", "branchname", "deliverystation",
        "deliverystationname", "pickupaddress", "stationaddress",
        "pickupstationaddress", "pointname", "siteaddress", "station",
        "cabinetname", "cabinetaddress", "vncabinetaddress",
    )
    /** Only explicitly station/cabinet-scoped address keys; bare "address"/"addr" is only read in pickup context. */
    private val ADDRESS_KEYS = setOf(
        "stationaddr", "siteaddr", "pickupstationaddr", "pickuppointaddr",
        "locationaddress", "vncabinetaddress", "cabinetaddress", "pickupaddress",
    )
    private val GENERIC_ADDRESS_KEYS = setOf("address", "addressdetail", "detailedaddress", "addr")
    private val CARRIER_KEYS = setOf(
        "carriername", "carrier", "companyname", "expresscompany", "expresscompanyname",
        "cpname", "expressname", "logisticscompany", "logisticsname", "carriercode",
        "shippingname", "cpcode", "cpcompanyname", "expresscompanycode",
    )
    private val SHELF_KEYS = setOf(
        "shelfcode", "shelfnumber", "shelfno", "shelf", "gridcode", "cellcode",
        "lockercode", "pickupshelf", "shelfnamedesc", "pickupcodeposition", "shelfdesc",
    )
    private val STATUS_KEYS = setOf(
        "statustag", "statusdesc", "statustext", "statusname", "orderstatusdesc",
        "deliverydisplay", "logisticstatusdesc", "logisticstatus", "pkgstatus",
        "packagestatus", "pickstatusdesc", "deliverystatusdesc", "shippingstatusdesc",
        "parcelstatusdesc", "pickupstatusdesc", "expressstatusdesc", "expressstatus",
        "parcelstatus", "pickupstatus", "deliverystatus", "status",
    )
    private val CODETYPE_KEYS = setOf(
        "pickupcodetype", "codetype", "pickupcodedesc", "pickupcodetypename",
    )

    private val HINTS = arrayOf(
        "pickup", "takecode", "取件", "parcel", "waybill", "mailno", "station",
        "collectcode", "pickcode", "selfpick", "自提",
        "verify_code", "verifycode", "cabinet", "pickup_code",
        "tracking_number", "shipping_name", "sign_code", "scancode",
    )

    private val PICKUP_RE = Regex("^[0-9A-Za-z][0-9A-Za-z\\-*#]{1,19}$")
    private val PICKUP_TEXT_RE = Regex("取件码[：:\\s为]*([0-9A-Za-z][0-9A-Za-z\\-]{1,15})")
    private val TRACKING_RE = Regex("^[A-Za-z0-9\\-]{6,40}$")
    private val UID_RE = Regex("^[0-9A-Za-z_\\-]{3,40}$")

    /** Cheap pre-filter so hooks never pay the JSON parse cost for unrelated responses. */
    fun looksInteresting(text: String): Boolean {
        if (text.length < 12) return false
        for (h in HINTS) {
            if (text.contains(h, ignoreCase = true)) return true
        }
        return false
    }

    fun scan(app: String, text: String): Findings {
        if (!looksInteresting(text)) return Findings(emptyList(), emptyList())
        val trimmed = text.trim()
        return try {
            val ctx = Ctx(app)
            when {
                trimmed.startsWith("{") -> {
                    val root = JSONObject(trimmed)
                    ctx.walk(root, emptyList())
                }
                trimmed.startsWith("[") -> {
                    val root = JSONArray(trimmed)
                    ctx.walkArray(root, emptyList())
                }
                else -> return Findings(emptyList(), emptyList())
            }
            ctx.finish()
        } catch (_: Throwable) {
            Findings(emptyList(), emptyList())
        }
    }

    private fun norm(key: String): String {
        val sb = StringBuilder(key.length)
        for (c in key) if (c.isLetterOrDigit()) sb.append(c.lowercaseChar())
        return sb.toString()
    }

    private fun phoneish(s: String): Boolean {
        if (s.isEmpty() || s.length > 24) return false
        var digits = 0
        for (c in s) {
            if (c.isDigit()) digits++ else if (c != '*' && c != '-') return false
        }
        return digits >= 4
    }

    private fun pickupish(s: String): Boolean {
        if (s.length !in 2..20) return false
        if (!PICKUP_RE.matches(s)) return false
        if (s.length > 10 && s.all { it.isDigit() }) return false // likely a timestamp/id
        return s.any { it.isDigit() }
    }

    private class Ctx(val app: String) {
        val accounts = LinkedHashMap<String, AccountInfo>()
        val parcels = LinkedHashMap<String, Parcel>()

        fun finish(): Findings = Findings(accounts.values.toList(), parcels.values.toList())

        fun walkArray(arr: JSONArray, path: List<String>) {
            for (i in 0 until arr.length()) {
                when (val v = arr.opt(i)) {
                    is JSONObject -> walk(v, path + "[]")
                    is JSONArray -> walkArray(v, path + "[]")
                }
            }
        }

        fun walk(obj: JSONObject, path: List<String>) {
            val map = HashMap<String, Any?>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.opt(k)
                if (v != null && v != JSONObject.NULL) map[norm(k)] = v
            }
            val pathNorm = path.joinToString("/")
            val ctxText = path.joinToString(" ") { it.lowercase() }

            collectAccount(obj, map, path, ctxText)
            collectParcel(map, path, pathNorm, ctxText, obj)

            // recurse
            val it = obj.keys()
            while (it.hasNext()) {
                val k = it.next()
                when (val v = obj.opt(k)) {
                    is JSONObject -> walk(v, path + k)
                    is JSONArray -> walkArray(v, path + k)
                }
            }
        }

        private fun str(map: Map<String, Any?>, keys: Set<String>): String {
            for (k in keys) {
                val v = map[k] ?: continue
                if (v is String) {
                    val t = v.trim()
                    if (t.isNotEmpty()) return t
                } else if (v is Number) {
                    return v.toString()
                }
            }
            return ""
        }

        private fun collectAccount(obj: JSONObject, map: Map<String, Any?>, path: List<String>, ctxText: String) {
            // Never manufacture accounts from nested order/address/mall/receiver/cabinet blocks.
            if (ctxText.contains("order") || ctxText.contains("address") || ctxText.contains("mall") ||
                ctxText.contains("receiver") || ctxText.contains("goods") || ctxText.contains("shipping") ||
                ctxText.contains("cabinet") || ctxText.contains("pickup")
            ) return
            val uid = str(map, UID_KEYS)
            val nick = str(map, NICK_KEYS)
            var phone = str(map, ACCOUNT_PHONE_KEYS)
            if (phone.isNotEmpty() && !phoneish(phone)) phone = ""
            val userish = path.size <= 1 ||
                ctxText.contains("user") || ctxText.contains("account") ||
                ctxText.contains("login") || ctxText.contains("member") ||
                ctxText.contains("profile") || ctxText.contains("passport") ||
                ctxText.contains("mine")
            // Only accept a real platform UID; never synthesize "phone:<num>" phantom accounts.
            if (uid.isNotEmpty() && UID_RE.matches(uid) && userish && (nick.isNotEmpty() || phone.isNotEmpty())) {
                val label = nick.ifEmpty { if (phone.isNotEmpty()) maskPhone(phone) else "" }
                accounts.putIfAbsent(uid, AccountInfo(app, uid, label, phone))
            }
        }

        private fun collectParcel(
            map: Map<String, Any?>,
            path: List<String>,
            pathNorm: String,
            ctxText: String,
            obj: JSONObject,
        ) {
            val pathCtx = ctxText.contains("pickup") || ctxText.contains("take") ||
                ctxText.contains("collect") || ctxText.contains("取件") || ctxText.contains("自提") ||
                ctxText.contains("cabinet") || ctxText.contains("shipping") || ctxText.contains("express")
            // Sibling keys in the same object also establish pickup context (e.g. PDD
            // CabinetInfo.Result: {"code": "...", "pickupCodeTip": "..."}).
            val siblingCtx = map.containsKey("pickupcodetip") || map.containsKey("showqrcodepickup") ||
                map.containsKey("verifycode") || map.containsKey("virtualnumber") ||
                map.containsKey("cabinetaddress") || map.containsKey("vncabinetaddress") ||
                map.containsKey("scancodeinfo")
            val pickupCtx = pathCtx || siblingCtx

            var pickup = ""
            for (k in PICKUP_KEYS) {
                val v = map[k] ?: continue
                pickup = extractCodeValue(v)
                if (pickup.isNotEmpty()) break
            }
            if (pickup.isEmpty() && pickupCtx) {
                pickup = extractCodeValue(map["code"] ?: map["codevalue"] ?: map["value"])
            }
            if (pickup.isNotEmpty() && !pickupish(pickup)) pickup = ""

            // text fallback: "取件码 8-2-3021" anywhere in string fields
            if (pickup.isEmpty()) {
                for (v in map.values) {
                    if (v is String) {
                        val m = PICKUP_TEXT_RE.find(v)
                        if (m != null && pickupish(m.groupValues[1])) {
                            pickup = m.groupValues[1]
                            break
                        }
                    }
                }
            }

            val tracking = str(map, TRACKING_KEYS).let { if (TRACKING_RE.matches(it)) it else "" }
            var station = str(map, STATION_KEYS).take(80)
            // Generic "address"/"addr" on order or shipping root objects is the buyer's home
            // delivery address, NOT a pickup station. Only read it inside explicit cabinet/pickup context.
            val cabinetAddressCtx = ctxText.contains("cabinet") || ctxText.contains("pickup") ||
                ctxText.contains("station") || siblingCtx
            val address = str(map, ADDRESS_KEYS).ifEmpty {
                if (cabinetAddressCtx) str(map, GENERIC_ADDRESS_KEYS) else ""
            }.take(120)
            var carrier = str(map, CARRIER_KEYS).take(40)
            // In PDD CabinetInfo.Result, "companyName" is the pickup station name, not the courier carrier.
            if (carrier.isNotEmpty() && (cabinetAddressCtx || isStationName(carrier))) {
                if (isStationName(carrier) || map.containsKey("pickupcodetip")) {
                    if (station.isEmpty()) station = carrier
                    carrier = ""
                }
            }
            val shelf = str(map, SHELF_KEYS).take(40)
            val rawStatus = str(map, STATUS_KEYS).take(40)
            val codeType = str(map, CODETYPE_KEYS).take(30)
            val barcode = str(map, BARCODE_KEYS).take(200)
            var phone = str(map, PHONE_KEYS)
            if (!phoneish(phone)) phone = ""
            val phoneTail = last4(phone)

            // Filter out Cainiao search-input echo objects (e.g. {"inputText":"...","mailNo":"...","type":"single"}).
            if (map.containsKey("inputtext") && pickup.isEmpty() && station.isEmpty()) return

            // Filter out bare PDD e-commerce order-list rows (have order_goods/order_amount/pay_status/combined_order_status
            // with only numeric status=4 and no pickup code / station / logistics traces). Ingesting those dumps months of
            // historical orders into the pickup list as "待更新驿站 · 运输中" and overwrites real logistics statuses.
            val isEcommerceOrderRow = map.containsKey("ordergoods") || map.containsKey("orderamount") ||
                map.containsKey("combinedorderstatus") || map.containsKey("paystatus")
            if (isEcommerceOrderRow && pickup.isEmpty() && station.isEmpty() && !map.containsKey("traces")) {
                return
            }

            // Never store raw numeric order/shipping status codes ("4", "20", "1", etc.) as status text.
            val status = when {
                rawStatus.isEmpty() -> ""
                rawStatus.all { it.isDigit() } -> {
                    val combined = map["combinedorderstatus"]?.toString()
                    val shipSt = map["shippingstatus"]?.toString()
                    if (isEcommerceOrderRow && (rawStatus == "4" || combined == "4" || shipSt == "2")) "已签收" else ""
                }
                else -> rawStatus
            }

            if (pickup.isEmpty() && tracking.isEmpty()) return
            if (pickup.isEmpty() && station.isEmpty() && status.isEmpty() && carrier.isEmpty()) return

            val key = (pickup + "|" + tracking + "|" + station).ifBlank { tracking }
            val raw = try {
                obj.toString().take(3000)
            } catch (_: Throwable) {
                ""
            }
            val existing = parcels[key]
            if (existing == null) {
                parcels[key] = Parcel(
                    key = "", app = app, accountUid = "", accountLabel = "",
                    pickupCode = pickup, barcode = barcode, codeType = codeType,
                    stationName = station, stationAddress = address,
                    carrier = carrier, trackingNo = tracking,
                    phoneTail = phoneTail, shelf = shelf, status = status,
                    updatedAt = System.currentTimeMillis(), raw = raw,
                )
            } else if (existing.pickupCode.isEmpty() && pickup.isNotEmpty()) {
                parcels[key] = existing.copy(pickupCode = pickup, phoneTail = existing.phoneTail.ifEmpty { phoneTail })
            }
        }

        private fun extractCodeValue(v: Any?): String = when (v) {
            is String -> if (pickupish(v.trim())) v.trim() else ""
            is Number -> v.toString()
            is JSONObject -> {
                var out = ""
                for (k in PICKUP_CHILD_CODE_KEYS) {
                    val c = v.opt(k)
                    if (c is String && pickupish(c.trim())) {
                        out = c.trim(); break
                    } else if (c is Number) {
                        out = c.toString(); break
                    }
                }
                out
            }
            is JSONArray -> {
                var out = ""
                for (i in 0 until v.length()) {
                    val c = v.opt(i)
                    val s = when (c) {
                        is String -> if (pickupish(c.trim())) c.trim() else ""
                        is JSONObject -> extractCodeValue(c)
                        else -> ""
                    }
                    if (s.isNotEmpty()) { out = s; break }
                }
                out
            }
            else -> ""
        }
    }

    private fun isStationName(s: String): Boolean {
        return listOf("驿站", "快递柜", "丰巢", "多多", "兔喜", "妈妈驿站", "快递超市", "快递点", "自提", "代收", "收发室", "门卫")
            .any { s.contains(it) }
    }

    fun maskPhone(phone: String): String {
        val d = phone.filter { it.isDigit() }
        return if (d.length >= 4) "尾号" + d.takeLast(4) else phone
    }

    fun last4(phone: String): String = PhoneTail.tail(phone)
}
