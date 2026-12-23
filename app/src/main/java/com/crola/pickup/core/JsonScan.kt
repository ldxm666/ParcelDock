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
        "tracking_number", "trackingno", "shipping_name", "sign_code", "scancode",
        "combine_track_list", "combine_list", "package_list", "waiting_list", "package_out_list",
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

        fun walkArray(arr: JSONArray, path: List<String>, parentStation: String = "", parentAddr: String = "") {
            for (i in 0 until arr.length()) {
                when (val v = arr.opt(i)) {
                    is JSONObject -> walk(v, path + "[]", parentStation, parentAddr)
                    is JSONArray -> walkArray(v, path + "[]", parentStation, parentAddr)
                }
            }
        }

        fun walk(obj: JSONObject, path: List<String>, parentStation: String = "", parentAddr: String = "") {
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
            collectParcel(map, path, pathNorm, ctxText, obj, parentStation, parentAddr)

            // Propagate station context from PDD trackbox combine_list parent group into child track items.
            var childStation = parentStation
            var childAddr = parentAddr
            if (map.containsKey("combinetracklist") || ctxText.contains("combine_list")) {
                val groupStn = str(map, setOf("companyname", "stationname", "cabinetname")).take(80)
                val groupAddr = str(map, setOf("address", "stationaddr")).take(120)
                if (groupStn.isNotEmpty()) childStation = groupStn
                if (groupAddr.isNotEmpty()) childAddr = groupAddr
            }

            // recurse (skip cabinet_info child when already folded into its parent shipping/track parcel)
            val skipCabinetChild = map.containsKey("traces") &&
                (map.containsKey("trackingnumber") || map.containsKey("trackingno"))
            val it = obj.keys()
            while (it.hasNext()) {
                val k = it.next()
                if (skipCabinetChild && norm(k) == "cabinetinfo") continue
                when (val v = obj.opt(k)) {
                    is JSONObject -> walk(v, path + k, childStation, childAddr)
                    is JSONArray -> walkArray(v, path + k, childStation, childAddr)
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
            parentStation: String = "",
            parentAddr: String = "",
        ) {
            val pathCtx = ctxText.contains("pickup") || ctxText.contains("take") ||
                ctxText.contains("collect") || ctxText.contains("取件") || ctxText.contains("自提") ||
                ctxText.contains("cabinet") || ctxText.contains("shipping") || ctxText.contains("express") ||
                ctxText.contains("combine_track") || ctxText.contains("package_list") ||
                ctxText.contains("waiting_list") || ctxText.contains("package_out_list")
            // Sibling keys in the same object also establish pickup context (e.g. PDD
            // CabinetInfo.Result: {"code": "...", "pickupCodeTip": "..."}).
            val siblingCtx = map.containsKey("pickupcodetip") || map.containsKey("showqrcodepickup") ||
                map.containsKey("verifycode") || map.containsKey("virtualnumber") ||
                map.containsKey("cabinetaddress") || map.containsKey("vncabinetaddress") ||
                map.containsKey("scancodeinfo") || map.containsKey("pickcode")
            val pickupCtx = pathCtx || siblingCtx

            val nestedCab = map["cabinetinfo"] as? JSONObject
            val nestedScan = map["scancodeinfo"] as? JSONObject

            var pickup = ""
            for (k in PICKUP_KEYS) {
                val v = map[k] ?: continue
                pickup = extractCodeValue(v)
                if (pickup.isNotEmpty()) break
            }
            if (pickup.isEmpty() && nestedCab != null) {
                for (k in listOf("pick_code", "pickup_code", "code", "verify_code", "take_code")) {
                    val v = nestedCab.opt(k)
                    if (v != null && v != JSONObject.NULL) {
                        val c = extractCodeValue(v)
                        if (c.isNotEmpty()) {
                            pickup = c
                            break
                        }
                    }
                }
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
            if (station.isEmpty() && nestedCab != null) {
                station = listOf("cabinet_name", "station_name", "name", "title", "company_name")
                    .firstNotNullOfOrNull { k -> nestedCab.optString(k).trim().takeIf { it.isNotEmpty() && it != "null" } }
                    .orEmpty().take(80)
            }
            // Generic "address"/"addr" on order or shipping root objects is the buyer's home
            // delivery address, NOT a pickup station. Only read it inside explicit cabinet/pickup/station context.
            val stationListCtx = ctxText.contains("package_list") || ctxText.contains("waiting_list") ||
                ctxText.contains("package_out_list") || ctxText.contains("combine_track")
            val cabinetAddressCtx = ctxText.contains("cabinet") || ctxText.contains("pickup") ||
                ctxText.contains("station") || stationListCtx || siblingCtx
            var address = str(map, ADDRESS_KEYS).ifEmpty {
                if (cabinetAddressCtx) str(map, GENERIC_ADDRESS_KEYS) else ""
            }.take(120)
            if (address.isEmpty() && nestedCab != null) {
                address = nestedCab.optString("address").trim().takeIf { it != "null" }.orEmpty().take(120)
            }
            if (station.isEmpty() && parentStation.isNotEmpty()) station = parentStation
            if (address.isEmpty() && parentAddr.isNotEmpty()) address = parentAddr
            if (station.isEmpty() && stationListCtx && address.isNotEmpty()) {
                station = address.take(80)
                address = ""
            }
            var carrier = str(map, CARRIER_KEYS).take(40)
            // In PDD CabinetInfo.Result, "companyName" is the pickup station name, not the courier carrier.
            if (carrier.isNotEmpty() && (cabinetAddressCtx || isStationName(carrier))) {
                if (isStationName(carrier) || map.containsKey("pickupcodetip")) {
                    if (station.isEmpty()) station = carrier
                    carrier = ""
                }
            }
            var shelf = str(map, SHELF_KEYS).take(40)
            if (shelf.isEmpty() && nestedCab != null) {
                shelf = nestedCab.optString("shelf").trim().takeIf { it != "null" }.orEmpty().take(40)
            }
            var rawStatus = str(map, STATUS_KEYS).take(40)
            // Extract latest trace statusTag / info when present (e.g. PDD /api/express/shipping/track).
            val tracesArr = map["traces"] as? JSONArray
            val latestTrace = tracesArr?.optJSONObject(0)
            if (latestTrace != null && (rawStatus.isEmpty() || rawStatus.all { it.isDigit() })) {
                val tag = latestTrace.optString("statusTag").trim().takeIf { it.isNotEmpty() && it != "null" }
                val info = latestTrace.optString("info").trim()
                rawStatus = when {
                    !tag.isNullOrEmpty() -> tag
                    info.contains("已签收") || info.contains("已取件") -> "已签收"
                    info.contains("待取件") || info.contains("已到达") || info.contains("代收") -> "待取件"
                    info.contains("派送") -> "派送中"
                    info.contains("暂无物流") -> "已发货"
                    info.isNotEmpty() -> "运输中"
                    else -> rawStatus
                }
            }
            if (ctxText.contains("package_out_list") && rawStatus.isEmpty()) {
                rawStatus = "已取件"
            }
            val codeType = str(map, CODETYPE_KEYS).take(30)
            var barcode = str(map, BARCODE_KEYS).take(200)
            if (barcode.isEmpty() && nestedScan != null) {
                barcode = nestedScan.optString("scan_code_display")
                    .ifEmpty { nestedScan.optString("scanCodeDisplay") }
                    .ifEmpty { nestedScan.optString("scan_code") }
                    .trim().takeIf { it != "null" }.orEmpty().take(200)
            }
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

        private fun cleanCodeToken(raw: String): String {
            var t = raw.trim()
            if (t.startsWith("取件码")) t = t.removePrefix("取件码").trim(' ', ':', '：')
            if (t.startsWith("提货码")) t = t.removePrefix("提货码").trim(' ', ':', '：')
            return t
        }

        private fun extractCodeValue(v: Any?): String = when (v) {
            is String -> cleanCodeToken(v).let { if (pickupish(it)) it else "" }
            is Number -> v.toString()
            is JSONObject -> {
                var out = ""
                for (k in PICKUP_CHILD_CODE_KEYS) {
                    val c = v.opt(k)
                    if (c is String) {
                        val cleaned = cleanCodeToken(c)
                        if (pickupish(cleaned)) {
                            out = cleaned; break
                        }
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
                        is String -> cleanCodeToken(c).let { if (pickupish(it)) it else "" }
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
