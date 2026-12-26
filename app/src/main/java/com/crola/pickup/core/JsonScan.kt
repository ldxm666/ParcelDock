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
        "stationorderpickupcode", "cabinetcode", "selfpickcode", "pickupcodelist", "pickupno",
        "deliverycode",
    )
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
        "trackingnumber", "ertrackingnumber", "trackingno", "waybillno", "waybillcode", "waybillnumber",
        "mailno", "mailnostr", "cnmailno", "expressno", "expressnumber", "expresscode",
        "expressbillno", "billcode", "billno", "orderwaybillno", "logisticsno", "logisticsnumber",
        "logisticno", "logisticnumber", "trackno", "mailnumber", "expressorderno", "waybillid",
    )
    private val STATION_KEYS = setOf(
        "pickupstationname", "pickupstation", "pickuppointname", "pickuppoint",
        "stationname", "sitename", "storename", "branchname", "deliverystation",
        "deliverystationname", "pickupaddress", "stationaddress",
        "pickupstationaddress", "pointname", "siteaddress", "station",
        "cabinetname", "cabinetaddress", "vncabinetaddress", "servicecardtitle",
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
        "shippingname", "cpcode", "cpcompanyname", "expresscompanycode", "partnername",
        "resourcecode",
    )
    private val SHELF_KEYS = setOf(
        "shelfcode", "shelfnumber", "shelfno", "stationshelfmap", "shelf", "gridcode", "cellcode",
        "lockercode", "pickupshelf", "shelfnamedesc", "pickupcodeposition", "shelfdesc",
    )
    private val STATUS_KEYS = setOf(
        "statustag", "statusdesc", "statustext", "statusname", "orderstatusdesc", "logisticsstatusdesc", "logisticsstatus",
        "deliverydisplay", "logisticstatusdesc", "logisticstatus", "pkgstatus",
        "packagestatus", "pickstatusdesc", "deliverystatusdesc", "shippingstatusdesc",
        "parcelstatusdesc", "pickupstatusdesc", "expressstatusdesc", "expressstatus",
        "parcelstatus", "pickupstatus", "deliverystatus", "actioncode", "originalaction", "status",
    )
    private val CODETYPE_KEYS = setOf(
        "pickupcodetype", "codetype", "pickupcodedesc", "pickupcodetypename",
    )

    private val HINTS = arrayOf(
        "pickup", "takecode", "取件", "parcel", "waybill", "mailno", "station",
        "collectcode", "pickcode", "selfpick", "自提", "authcode", "deliverycode",
        "cabinet", "pickup_code", "pick_code", "mail_no", "express_no", "expressno", "trackingnumber",
        "logisticsno", "logistics_no", "logisticsnumber", "track_no", "packagestation", "stationorderpickupcode",
        "packagejumpparams", "featureobj", "lastlogisticdetail", "packageslotr1", "agent_sign", "sta_inbound",
        "tracking_number", "ertracking_number", "express_hint", "express_tab",
        "trackingno", "shipping_name", "sign_code", "scancode",
        "combine_track_list", "combine_list", "package_list", "waiting_list", "package_out_list",
    )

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

    private fun pickupish(s: String): Boolean = ParcelFields.pickup(s).isNotEmpty()

    private class Ctx(val app: String) {
        val accounts = LinkedHashMap<String, AccountInfo>()
        val parcels = ArrayList<Parcel>()

        fun finish(): Findings = Findings(accounts.values.toList(), ParcelFields.combine(parcels))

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
            val ctxText = path.joinToString(" ") { it.lowercase() }

            if (app == "cainiao" && path.any { norm(it) in setOf("history", "historylist", "historypackages",
                    "historypackagelist", "signedhistory", "deletedpackages", "searchhistory") }) return
            collectAccount(map, path, ctxText)
            collectParcel(map, ctxText, obj, parentStation, parentAddr)

            // Propagate station context from PDD trackbox combine_list parent group into child track items.
            var childStation = parentStation
            var childAddr = parentAddr
            if (map.containsKey("combinetracklist") || ctxText.contains("combine_list")) {
                val groupStn = str(map, setOf("companyname", "stationname", "cabinetname")).take(80)
                val groupAddr = str(map, setOf("address", "stationaddr")).take(120)
                if (groupStn.isNotEmpty()) childStation = groupStn
                if (groupAddr.isNotEmpty()) childAddr = groupAddr
            }

            // recurse (skip folded child blocks so cabinet_info / express_hint / extra_info never emit duplicate rows)
            val isOrderRow = map.containsKey("ordergoods") || map.containsKey("orderamount") ||
                map.containsKey("combinedorderstatus") || map.containsKey("paystatus")
            val skipCabinetChild = TRACKING_KEYS.any { ParcelFields.tracking(map[it]?.toString().orEmpty()).isNotEmpty() }
            val skipOrderHintChild = isOrderRow || map.containsKey("ordersn")
            val it = obj.keys()
            while (it.hasNext()) {
                val k = it.next()
                val nk = norm(k)
                if (skipCabinetChild && nk in setOf("cabinetinfo", "packagestation", "feature", "featureobj", "packageutargs", "packagejumpparams")) continue
                if (skipOrderHintChild && nk in setOf("expresshint", "extrainfo", "orderbuttons")) continue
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

        private fun collectAccount(map: Map<String, Any?>, path: List<String>, ctxText: String) {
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
                map.containsKey("virtualnumber") ||
                map.containsKey("cabinetaddress") || map.containsKey("vncabinetaddress") ||
                map.containsKey("scancodeinfo") || map.containsKey("pickcode")
            val pickupCtx = pathCtx || siblingCtx

            if (ctxText.contains("login") || ctxText.contains("captcha") ||
                map.keys.any { it in setOf("smscode", "logincode", "password", "captcha") }
            ) return
            val nestedCab = map["cabinetinfo"] as? JSONObject ?: map["packagestation"] as? JSONObject
            val nestedScan = map["scancodeinfo"] as? JSONObject
            val nestedFeature = parseJsonObjectOrString(map["feature"])
            val nestedFeatureObj = map["featureobj"] as? JSONObject
            val nestedJumpParams = parseJsonObjectOrString(map["packagejumpparams"])
            val nestedBizData = parseJsonObjectOrString(map["bizdata"]) ?: map["packageinfodto"] as? JSONObject
            val nestedExtraHint = (map["extrainfo"] as? JSONObject)?.optJSONObject("order_hint")
            val nestedExpressHint = map["expresshint"] as? JSONObject
            val expressHintMsg = nestedExpressHint?.optString("message").orEmpty().trim()
                .takeIf { it.isNotEmpty() && !it.equals("null", true) }.orEmpty()

            var pickup = ""
            for (k in PICKUP_KEYS) {
                val v = map[k] ?: continue
                pickup = extractCodeValue(v)
                if (pickup.isNotEmpty()) break
            }
            if (pickup.isEmpty()) pickup = ParcelFields.pickupFrom(nestedCab)
            if (pickup.isEmpty()) pickup = ParcelFields.pickupFrom(nestedCab, listOf("authCode", "code", "verify_code", "verifyCode"))
            if (pickup.isEmpty()) pickup = ParcelFields.pickupFrom(nestedFeature)
            if (pickup.isEmpty()) pickup = ParcelFields.pickupFrom(nestedFeature, listOf("authCode"))
            if (pickup.isEmpty()) pickup = ParcelFields.pickupFrom(nestedFeatureObj)
            if (pickup.isEmpty()) pickup = ParcelFields.pickupFrom(nestedJumpParams)
            if (pickup.isEmpty()) pickup = ParcelFields.pickupFrom(nestedJumpParams, listOf("authCode"))
            if (pickup.isEmpty()) pickup = ParcelFields.pickupFrom(nestedBizData)
            if (pickup.isEmpty()) pickup = ParcelFields.pickupFrom(nestedBizData, listOf("authCode"))
            if (pickup.isEmpty() && expressHintMsg.isNotEmpty()) {
                pickup = ParcelFields.extractPickupFromText(expressHintMsg)
            }
            // Cainiao PickUpPackageDTO & DinamicX cards render the pickup code directly in title /
            // richTitle.attributedNodes / packageSlotR1..R3 / primaryText without a pickupCode key.
            val isCainiaoCard = app == "cainiao" && (
                map.containsKey("packageutargs") || map.containsKey("packageslotr1") ||
                    map.containsKey("packagejumpparams") || map.containsKey("packagestation") ||
                    map.containsKey("richtitle")
                )
            if (pickup.isEmpty() && isCainiaoCard) {
                pickup = extractCainiaoCardPickupCode(map)
            }
            val stationContext = siblingCtx || ctxText.contains("cabinet") || ctxText.contains("station") ||
                ctxText.contains("pickup") || ctxText.contains("waiting_list") || ctxText.contains("package_list") ||
                parentStation.isNotEmpty() || map.containsKey("stationname")
            if (pickup.isEmpty() && stationContext) {
                pickup = extractCodeValue(map["verifycode"] ?: map["authcode"])
            }
            if (pickup.isEmpty() && pickupCtx && stationContext) {
                pickup = extractCodeValue(map["code"] ?: map["codevalue"] ?: map["value"])
            }
            if (pickup.isNotEmpty() && !pickupish(pickup)) pickup = ""

            // text fallback: "取件码 8-2-3021" / "取件码是 8472 9103" / "开柜码：【123456】" in strings or traces
            if (pickup.isEmpty()) {
                for (v in map.values) {
                    if (v is String) {
                        val found = ParcelFields.extractPickupFromText(v)
                        if (found.isNotEmpty()) {
                            pickup = found
                            break
                        }
                    }
                }
            }
            if (pickup.isEmpty()) {
                val traces = map["traces"] as? JSONArray
                if (traces != null) {
                    for (ti in 0 until minOf(3, traces.length())) {
                        val info = traces.optJSONObject(ti)?.optString("info").orEmpty()
                        val found = ParcelFields.extractPickupFromText(info)
                        if (found.isNotEmpty()) {
                            pickup = found
                            break
                        }
                    }
                }
            }
            if (pickup.isEmpty()) {
                val signInfo = map["signcodeinfo"] as? JSONObject
                if (signInfo != null) {
                    pickup = ParcelFields.pickupFrom(signInfo, listOf("sign_code", "signCode"))
                }
            }

            val tracking = TRACKING_KEYS.firstNotNullOfOrNull { key ->
                ParcelFields.tracking(map[key]?.toString().orEmpty()).ifEmpty { null }
            }.orEmpty()
                .ifEmpty { ParcelFields.trackingFrom(nestedCab) }
                .ifEmpty { ParcelFields.trackingFrom(nestedJumpParams) }
                .ifEmpty { ParcelFields.trackingFrom(nestedBizData) }
                .ifEmpty { ParcelFields.trackingFrom(map["packageutargs"] as? JSONObject) }
                .ifEmpty { ParcelFields.trackingFrom(nestedExtraHint) }
                .ifEmpty { extractTrackingFromExpressHint(nestedExpressHint) }
                .ifEmpty { extractTrackingFromOrderButtons(map["orderbuttons"] as? JSONArray) }
            if (tracking.isNotEmpty() && pickup.equals(tracking, ignoreCase = true)) pickup = ""
            var station = str(map, STATION_KEYS).take(80)
            if (station.isEmpty() && nestedCab != null) {
                station = listOf(
                    "stationName", "siteName", "cabinetName", "cabinet_name",
                    "station_name", "name", "title", "company_name",
                    "cabinet_address", "vn_cabinet_address",
                )
                    .firstNotNullOfOrNull { k -> nestedCab.optString(k).trim().takeIf { it.isNotEmpty() && it != "null" } }
                    .orEmpty().take(80)
            }
            if (station.isEmpty() && nestedJumpParams != null) {
                station = listOf("serviceCardTitle", "stationName", "siteName")
                    .firstNotNullOfOrNull { k -> nestedJumpParams.optString(k).trim().takeIf { it.isNotEmpty() && it != "null" } }
                    .orEmpty().take(80)
            }
            if (station.isEmpty()) {
                val detailText = str(map, setOf("lastlogisticdetail", "lastlogisticsdetail", "structurelogisticdetail"))
                if (detailText.isNotEmpty()) station = ParcelFields.extractStationFromText(detailText)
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
                address = listOf("stationDeliveryAddress", "cabinet_address", "vn_cabinet_address", "address")
                    .firstNotNullOfOrNull { k -> nestedCab.optString(k).trim().takeIf { it.isNotEmpty() && it != "null" } }
                    .orEmpty()
                    .replace("^^^", "").trim().take(120)
            }
            if (address == station) address = ""
            if (station.isEmpty() && parentStation.isNotEmpty()) station = parentStation
            if (address.isEmpty() && parentAddr.isNotEmpty()) address = parentAddr
            if (station.isEmpty() && stationListCtx && address.isNotEmpty()) {
                station = address.take(80)
                address = ""
            }
            var carrier = str(map, CARRIER_KEYS).take(40)
            if (carrier.isEmpty() && expressHintMsg.isNotEmpty()) {
                carrier = extractCarrierFromHint(expressHintMsg)
            }
            // In PDD CabinetInfo.Result, "companyName" is the pickup station name, not the courier carrier.
            if (carrier.isNotEmpty() && (cabinetAddressCtx || isStationName(carrier))) {
                if (isStationName(carrier) || map.containsKey("pickupcodetip")) {
                    if (station.isEmpty()) station = carrier
                    carrier = ""
                }
            }
            var shelf = str(map, SHELF_KEYS).take(40)
            if (shelf.isEmpty() && nestedCab != null) {
                shelf = ParcelFields.stationShelf(nestedCab)
            }
            var rawStatus = str(map, STATUS_KEYS).take(40)
            if (rawStatus.equals("AGENT_SIGN", true) || rawStatus.equals("STA_INBOUND", true) ||
                rawStatus.equals("SH_INBOUND", true) || rawStatus.equals("STATION_INBOUND", true)
            ) {
                rawStatus = "待取件"
            } else if (rawStatus.equals("STA_SIGN", true) || rawStatus.equals("SH_SIGN", true) ||
                rawStatus.equals("SIGN_SUCCESS", true)
            ) {
                rawStatus = "已签收"
            }
            val hintStatus = if (expressHintMsg.isNotEmpty()) extractStatusFromHint(expressHintMsg) else ""
            if (hintStatus.isNotEmpty() && (rawStatus.isEmpty() || rawStatus.all { it.isDigit() })) {
                rawStatus = hintStatus
            }
            // Extract latest trace statusTag / info when present (e.g. PDD /api/express/shipping/track).
            val tracesArr = map["traces"] as? JSONArray
            val pddEvent = if (app == "pdd") PddFacts.latest(tracesArr) else null
            val latestTrace = pddEvent?.row ?: tracesArr?.optJSONObject(0)
            if (pddEvent?.status == "已取件" || pddEvent?.status == "待取件" && !ParcelFields.collected(rawStatus)) {
                rawStatus = pddEvent.status
            }
            if (latestTrace != null && (rawStatus.isEmpty() || rawStatus.all { it.isDigit() })) {
                val tag = latestTrace.optString("statusTag").trim().takeIf { it.isNotEmpty() && it != "null" }
                val info = latestTrace.optString("info").trim()
                rawStatus = when {
                    !tag.isNullOrEmpty() -> tag
                    ParcelFields.collected(info) -> "已签收"
                    ParcelFields.awaitingPickup(info) || info.contains("已到达") -> "待取件"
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

            // Filter out bare historical PDD e-commerce order-list rows (status=4 / combined_order_status=4
            // or rows with no pickup code, station, traces, or active express_hint). Active "待收货" rows
            // carrying express_hint (e.g. "运输中 圆通快递..." / "待取件 邮政快递包裹...") or nested
            // extra_info.order_hint.ertracking_number are preserved so opening "我的订单" captures them too.
            val isEcommerceOrderRow = map.containsKey("ordergoods") || map.containsKey("orderamount") ||
                map.containsKey("combinedorderstatus") || map.containsKey("paystatus")
            val combinedNum = map["combinedorderstatus"]?.toString().orEmpty()
            val statusNum = map["status"]?.toString().orEmpty()
            val shipStNum = map["shippingstatus"]?.toString().orEmpty()
            val hintIsActive = hintStatus in setOf("待取件", "派送中", "运输中", "已发货")
            val isCompletedOrderRow = isEcommerceOrderRow && !hintIsActive &&
                (combinedNum == "4" || statusNum == "4" || shipStNum == "2" || hintStatus == "已签收")
            val hasActiveOrderLogistics = !isCompletedOrderRow && (
                expressHintMsg.isNotEmpty() ||
                    ParcelFields.trackingFrom(nestedExtraHint).isNotEmpty()
                )
            if (isEcommerceOrderRow && pickup.isEmpty() && station.isEmpty() &&
                !map.containsKey("traces") && !hasActiveOrderLogistics
            ) {
                return
            }

            // Never store raw numeric order/shipping status codes ("4", "20", "1", etc.) as status text.
            var status = when {
                rawStatus.isEmpty() -> if (hasActiveOrderLogistics) "运输中" else ""
                rawStatus.all { it.isDigit() } -> {
                    if (isCompletedOrderRow) "已签收"
                    else if (hasActiveOrderLogistics) "运输中"
                    else ""
                }
                else -> rawStatus
            }

            if (pickup.isEmpty() && tracking.isEmpty()) return
            val body = obj.toString()
            val raw = body.take(3000)
            var eventTime = pddEvent?.time?.takeIf { it > 0 } ?: System.currentTimeMillis()
            if (app == "cainiao") {
                val resolved = CainiaoFacts.status(body, status, pickup)
                if (resolved.isEmpty()) return
                if (!(status == "SIGN" && resolved == "已签收")) status = resolved
                val time = com.crola.pickup.store.ParcelTime
                val signed = if (ParcelFields.collected(status)) time.signedTime(body) else 0L
                eventTime = signed.takeIf { it > 0 } ?: time.eventTimeMs(body, fallbackTs = eventTime)
            }
            if (pickup.isEmpty() && station.isEmpty() && status.isEmpty() && carrier.isEmpty()) return
            // Keep every observation until combine() has merged status, shelf and scan data.
            parcels += Parcel(
                key = "", app = app, accountUid = "", accountLabel = "",
                pickupCode = pickup, barcode = barcode, codeType = codeType,
                stationName = station, stationAddress = address,
                carrier = carrier, trackingNo = tracking,
                phoneTail = phoneTail, shelf = shelf, status = status,
                updatedAt = eventTime, raw = raw,
                purchase = com.crola.pickup.model.Purchase.from(obj),
            )
        }

        private fun extractCodeValue(v: Any?): String = ParcelFields.pickupValue(v)

        private fun parseJsonObjectOrString(v: Any?): JSONObject? = when (v) {
            is JSONObject -> v
            is String -> {
                val t = v.trim()
                if (t.startsWith("{") && t.endsWith("}")) runCatching { JSONObject(t) }.getOrNull() else null
            }
            else -> null
        }

        /**
         * Extracts a pickup code from Cainiao PickUpPackageDTO / DinamicX card fields (`title`,
         * `richTitle.attributedNodes[].text`, `packageSlotR1..R3.text`, `primaryText`).
         * Strict guards prevent dates (`11-24`), times (`12:14`), or prose from being misread.
         */
        private fun extractCainiaoCardPickupCode(map: Map<String, Any?>): String {
            val candidates = ArrayList<String>()
            fun collectText(v: Any?) {
                when (v) {
                    is String -> if (v.isNotBlank()) candidates.add(v.trim())
                    is JSONObject -> {
                        val t = v.optString("text").trim()
                        if (t.isNotEmpty() && !t.equals("null", true)) candidates.add(t)
                        val nodes = v.optJSONArray("attributedNodes")
                        if (nodes != null) {
                            for (i in 0 until minOf(8, nodes.length())) {
                                val nt = nodes.optJSONObject(i)?.optString("text")?.trim().orEmpty()
                                if (nt.isNotEmpty()) candidates.add(nt)
                            }
                        }
                    }
                }
            }
            for (k in listOf("title", "richtitle", "packageslotr1", "packageslotr2", "packageslotr3", "primarytext")) {
                collectText(map[k])
            }
            for (raw in candidates) {
                ParcelFields.extractPickupFromText(raw).takeIf { it.isNotEmpty() }?.let { return it }
                // Exact bare shelf/pickup code (matches Cainiao's own PickUpPackageListAdapter: no Chinese chars).
                val compact = raw.trim()
                if (compact.any { it in '\u4e00'..'\u9fa5' } || compact.contains(':') || compact.contains('/')) continue
                if (CAINIAO_BARE_PICKUP_RE.matches(compact) && !MONTH_DAY_RE.matches(compact)) {
                    val clean = ParcelFields.pickup(compact)
                    if (clean.isNotEmpty()) return clean
                }
            }
            return ""
        }

        private fun extractTrackingFromUrl(url: String): String {
            if (url.isBlank()) return ""
            val m = URL_TRACKING_RE.find(url) ?: return ""
            return ParcelFields.tracking(m.groupValues[1])
        }

        private fun extractTrackingFromExpressHint(hint: JSONObject?): String {
            if (hint == null) return ""
            ParcelFields.trackingFrom(hint).takeIf { it.isNotEmpty() }?.let { return it }
            ParcelFields.trackingFrom(hint.optJSONObject("extra_map")).takeIf { it.isNotEmpty() }?.let { return it }
            ParcelFields.trackingFrom(hint.optJSONObject("extend_map")).takeIf { it.isNotEmpty() }?.let { return it }
            return extractTrackingFromUrl(hint.optString("url"))
        }

        private fun extractTrackingFromOrderButtons(buttons: JSONArray?): String {
            if (buttons == null) return ""
            for (i in 0 until minOf(12, buttons.length())) {
                val btn = buttons.optJSONObject(i) ?: continue
                val tv = btn.opt("type_value")
                when (tv) {
                    is JSONObject -> {
                        ParcelFields.trackingFrom(tv).takeIf { it.isNotEmpty() }?.let { return it }
                        for (k in listOf("url", "param", "path")) {
                            extractTrackingFromUrl(tv.optString(k)).takeIf { it.isNotEmpty() }?.let { return it }
                        }
                    }
                    is String -> extractTrackingFromUrl(tv).takeIf { it.isNotEmpty() }?.let { return it }
                }
            }
            return ""
        }
    }

    private val URL_TRACKING_RE = Regex("""(?:tracking_number|ertracking_number|trackingNo|mail_no|waybill_no)=([A-Za-z0-9\-]{6,40})""", RegexOption.IGNORE_CASE)
    private val CAINIAO_BARE_PICKUP_RE = Regex("""^(?:[A-Za-z0-9]{1,3}(?:-[A-Za-z0-9]{1,6}){1,2}|[A-Za-z]?\d{4,8}|\d{3,4}\s+\d{3,4})$""")
    private val MONTH_DAY_RE = Regex("""^(?:0?[1-9]|1[0-2])-(?:0?[1-9]|[12]\d|3[01])$""")
    private val KNOWN_CARRIERS = listOf(
        "邮政快递包裹", "中国邮政", "邮政EMS", "EMS", "中通快递", "圆通快递", "圆通速递",
        "申通快递", "韵达快递", "极兔速递", "顺丰速运", "顺丰快运", "京东快递", "京东物流",
        "德邦快递", "菜鸟速递", "丹鸟快递", "百世快递", "天天快递", "跨越速运", "安能物流",
    )

    internal fun extractCarrierFromHint(text: String): String {
        for (c in KNOWN_CARRIERS) {
            if (text.contains(c)) return c
        }
        return ""
    }

    internal fun extractStatusFromHint(text: String): String = when {
        ParcelFields.awaitingPickup(text) || text.contains("已到达") || text.contains("已送达") -> "待取件"
        ParcelFields.collected(text) -> "已签收"
        text.contains("派送") || text.contains("派件") -> "派送中"
        text.contains("运输中") || text.contains("已揽收") || text.contains("离开") || text.contains("发往") -> "运输中"
        text.contains("已发货") -> "已发货"
        else -> ""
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
