package com.crola.pickup.model

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

/** Small, allow-listed portion of an order. Never forward a whole order to the image loader. */
data class Goods(val name: String, val spec: String = "", val quantity: Int = 0, val image: String = "")

data class Purchase(val platform: String = "", val items: List<Goods> = emptyList()) {
    val cover: String get() = items.firstOrNull { it.image.isNotEmpty() }?.image.orEmpty()
    val isEmpty: Boolean get() = platform.isEmpty() && items.isEmpty()

    fun label(app: String): String = platform.ifBlank {
        when (app) {
            Apps.PDD -> "拼多多"
            Apps.JD -> "京东"
            Apps.DOUYIN -> "抖音"
            Apps.SCREEN -> "截屏"
            else -> Apps.label(app)
        }
    }

    /** Keep multi-item orders and fill gaps from a later logistics response. */
    fun fill(other: Purchase): Purchase {
        if (other.isEmpty) return this
        if (isEmpty) return other
        val base = if (other.items.size > items.size) other.items else items
        val extras = if (base === items) other.items else items
        val merged = base.map { g ->
            val x = extras.singleOrNull { it.name == g.name && (it.spec == g.spec || it.spec.isBlank() || g.spec.isBlank()) }
                ?: extras.singleOrNull()?.takeIf { base.size == 1 && (it.name.isEmpty() || g.name.isEmpty()) }
                ?: return@map g
            Goods(g.name.ifEmpty { x.name }, g.spec.ifEmpty { x.spec },
                g.quantity.takeIf { it > 0 } ?: x.quantity, g.image.ifEmpty { x.image })
        }
        return Purchase(platform.ifBlank { other.platform }, merged)
    }

    fun encode(): String {
        if (isEmpty) return ""
        val list = JSONArray()
        for (i in items) list.put(JSONObject().put("name", i.name).put("spec", i.spec)
            .put("quantity", i.quantity).put("image", i.image))
        return JSONObject().put("platform", platform).put("items", list).toString()
    }

    companion object {
        private val imageDomains = setOf(
            "alicdn.com", "tbcdn.cn", "taobaocdn.com", "pddpic.com", "pinduoduo.com",
            "yangkeduo.com", "360buyimg.com", "jdimg.com", "byteimg.com", "douyinpic.com",
            "ecombdimg.com", "bytedance.com", "pddimg.com", "pstatp.com",
        )

        fun safeImage(value: String): String {
            val s = value.trim()
            if (s.isBlank() || s.length > 2048 || '\\' in s) return ""
            val url = when {
                s.startsWith("//") -> "https:$s"
                s.startsWith("http://") -> "https://" + s.removePrefix("http://")
                else -> s
            }
            val uri = runCatching { URI(url) }.getOrNull() ?: return ""
            val host = uri.host?.lowercase() ?: return ""
            if (uri.scheme != "https" || uri.userInfo != null || uri.port !in listOf(-1, 443)) return ""
            return url.takeIf { imageDomains.any { d -> host == d || host.endsWith(".$d") } }.orEmpty()
        }

        private fun platform(text: String) = when (text.trim().uppercase()) {
            "TAOBAO", "TB", "淘宝", "淘宝网", "淘宝购物", "TAOBAO.COM" -> "淘宝"
            "TMALL", "天猫", "天猫超市" -> "天猫"
            "XIANYU", "闲鱼", "GOOFISH" -> "闲鱼"
            "JD", "JINGDONG", "京东", "京东商城" -> "京东"
            "PDD", "PINDUODUO", "拼多多" -> "拼多多"
            "DOUYIN", "DY", "抖音", "抖音商城" -> "抖音"
            else -> ""
        }

        fun decode(s: String): Purchase {
            if (s.isEmpty()) return Purchase()
            val obj = runCatching { JSONObject(s) }.getOrNull() ?: return Purchase()
            val list = obj.optJSONArray("items") ?: JSONArray()
            val goods = buildList {
                for (i in 0 until minOf(8, list.length())) {
                    val o = list.optJSONObject(i) ?: continue
                    add(Goods(o.optString("name").take(128), o.optString("spec").take(96),
                        o.optInt("quantity").coerceIn(0, 9999), safeImage(o.optString("image"))))
                }
            }
            return Purchase(platform(obj.optString("platform")), goods)
        }

        fun fromRaw(s: String): Purchase {
            return LegacyJson.read(s)?.let(::from) ?: Purchase()
        }

        private val containers = setOf("ordergoods", "ordergoodslist", "goods", "goodsinfo", "goodslist", "goodsdetail",
            "item", "items", "iteminfo", "itemlist", "commodity", "commodityinfo", "commoditylist", "product",
            "productlist", "productinfo", "productinfos", "skulist", "skuinfo", "auction", "auctioninfo",
            "productinfolist", "warelist", "wareinfo", "packagegoods", "orderitems", "productcard", "packageitem")
        private val wrappers = setOf("feature", "featureobj", "orderinfo", "packageinfo", "packageinfodto",
            "bizdata", "packageutargs", "packagejumpparams", "extrainfo", "orderdetail", "tradeinfo", "itemdetail",
            "input", "lpccoredata", "logisticpredata", "featuremap")
        private fun fieldKey(k: String) = k.replace("_", "").lowercase()

        fun from(order: JSONObject): Purchase {
            val result = linkedSetOf<Goods>()
            var shop = ""
            var taoHint = false
            var budget = 48
            fun visit(node: Any?, inGoods: Boolean, depth: Int) {
                if (depth > 5 || budget-- <= 0 || result.size >= 8) return
                when (node) {
                    is JSONArray -> for (i in 0 until minOf(node.length(), 8)) visit(node.opt(i), inGoods, depth + 1)
                    is String -> if (node.length <= 65536 && node.trimStart().startsWith("{")) {
                        visit(runCatching { JSONObject(node) }.getOrNull(), inGoods, depth + 1)
                    }
                    is JSONObject -> {
                        val fields = node.keys().asSequence().associate { fieldKey(it) to node.opt(it) }
                        fun value(vararg keys: String): String {
                            for (k in keys) {
                                val v = fields[k]
                                if (v is String || v is Number) {
                                    val s = v.toString().trim()
                                    if (s.isNotBlank() && !s.equals("null", true)) return s
                                }
                            }
                            return ""
                        }
                        if (shop.isEmpty()) {
                            shop = listOf("pkgsource", "platform", "platformname", "ordersource", "ordersourcename", "sourceplatform", "sourceplatformname", "tradeplatform", "bizsource",
                                "source", "sourcename", "bizline", "tradefrom", "channelname", "shopplatform", "biztype")
                                .firstNotNullOfOrNull { k -> platform(value(k)).ifEmpty { null } }.orEmpty()
                            taoHint = taoHint || value("taobaoorderid", "tborderid", "taobaotradeid").isNotEmpty() ||
                                fields["istaobao"] == true || fields["istao"] == true || value("istao") in setOf("1", "true")
                        }
                        val name = value("goodsname", "goodstitle", "itemtitle", "itemname", "productname", "producttitle",
                            "skuname", "warename", "commodityname", "auctiontitle").ifBlank {
                            if (inGoods) value("title", "name") else ""
                        }.take(128)
                        val url = value("goodsthumburl", "goodsthumbnailurl", "goodsimgurl", "thumburl", "goodsimg", "goodsimage", "goodsimageurl", "goodspic",
                            "goodspicurl", "itempic", "itempicurl", "itemimage", "itemimageurl", "productimg", "productimage", "productimageurl", "productimgurl", "skupicurl", "skuimage", "wareimageurl",
                            "productpic", "productpicurl", "skupic", "wareimage", "wareimg", "auctionpic", "auctionpicturl", "itemimg", "itemimgurl", "itempicture", "productcover",
                            "commoditypic", "goodspicture", "packageimageurl").ifEmpty {
                            if (inGoods || name.isNotEmpty()) value("picurl", "imgurl", "imageurl", "coverurl", "thumb", "image", "img", "pic", "cover", "url") else ""
                        }.ifEmpty {
                            val image = fields["image"] as? JSONObject ?: fields["productimage"] as? JSONObject
                            image?.optJSONArray("url_list")?.optString(0).orEmpty()
                        }
                        // Some embedded package cards still contain JSON-escaped slashes after decoding.
                        val image = safeImage(url.replace("\\/", "/"))
                        if (name.isNotEmpty() || image.isNotEmpty()) {
                            val spec = value("spec", "specs", "skuspec", "goodsspec", "specification", "skudesc",
                                "skuattr", "skutext", "colorandsize", "specdesc").take(96)
                            val qty = value("goodsnumber", "goodsnum", "goodscount", "skunum", "quantity", "buycount", "itemnum",
                                "warenum", "productcount", "num", "count").toIntOrNull()?.takeIf { it in 1..9999 } ?: 0
                            result.add(Goods(name, spec, qty, image))
                        }
                        for ((k, v) in fields) {
                            if (k in containers || k in wrappers) visit(v, k in containers, depth + 1)
                        }
                    }
                }
            }
            visit(order, false, 0)
            val items = result.toMutableList()
            // Cainiao keeps the photo on the outer card and the title in packageJumpParams.
            val photo = items.singleOrNull { it.name.isBlank() && it.image.isNotBlank() }
            val named = items.singleOrNull { it.name.isNotBlank() }
            if (photo != null && named != null && (named.image.isEmpty() || photo.image == named.image)) {
                items[items.indexOf(named)] = named.copy(image = photo.image,
                    quantity = named.quantity.takeIf { it > 0 } ?: photo.quantity)
                items.remove(photo)
            }
            return Purchase(shop.ifBlank { if (taoHint) "淘宝" else "" }, items)
        }
    }
}
