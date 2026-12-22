package com.crola.pickup.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression suite for [ScreenPickupParser] using strictly synthetic data:
 *  - Verifies zero false-positive pickup codes from dates, phones, prices, room numbers,
 *    order numbers, versions, or non-pickup '-' numbers.
 *  - Verifies reliable standalone tracking number capture (prefixed, numeric, keyworded)
 *    even when no pickup code is present on screen.
 *  - Verifies real SMS / station cards / multi-parcel screens / outbound codes still parse accurately.
 */
class ScreenPickupParserTest {

    private fun linesOf(vararg texts: String): List<OcrLine> =
        texts.mapIndexed { idx, s -> OcrLine(s, top = 200 + idx * 60, bottom = 240 + idx * 60, left = 40, right = 900) }

    @Test
    fun rejectsHyphenFalsePositivesOnNonParcelScreen() {
        val res = ScreenPickupParser.parse(
            linesOf(
                "2025-11-12 14:30:05",
                "25-11-12",
                "11-12",
                "14-30-05",
                "版本 v1.0-1 / 8-11-1207 / 1-0-1",
                "客服热线 400-800-0001 固话 010-80000001",
                "联系电话 138-0013-8000",
                "满200-100 券后100-200元 预计3-5天",
                "收货地址：示例市某小区5-1-302室 示例路12-305号",
                "营业时间 08:00-22:00",
                "型号 K50-256 规格 A4-500",
                "订单号：251112-100000000001",
            )
        )
        assertEquals("Expected zero false positives on non-parcel screen", 0, res.parcels.size)
    }

    @Test
    fun capturesStandaloneTrackingOnLogisticsPageWithoutHyphenFalsePositives() {
        val res = ScreenPickupParser.parse(
            linesOf(
                "物流详情",
                "韵达快递 460000000123456 复制",
                "订单编号：4100000000000000001",
                "订单号：251112-100000000001",
                "运输中 · 预计 11-15 送达",
                "2025-11-12 09:15 快递已到达分拨中心",
                "客服电话 010-80000001 / 400-800-0001",
                "收货地址：示例路 5-1-302室",
                "满200-100 运费险",
            )
        )
        assertEquals(1, res.parcels.size)
        val p = res.parcels[0]
        assertEquals("", p.pickupCode)
        assertEquals("460000000123456", p.trackingNo)
        assertEquals("韵达快递", p.carrier)
        assertEquals("运输中", p.status)
    }

    @Test
    fun capturesPrefixedAndExplicitTrackingNumbersWithoutPickupCode() {
        val cases = listOf(
            listOf("快递单号：SF1000000001234") to ("SF1000000001234" to "顺丰速运"),
            listOf("运单号", "YT0000000001234") to ("YT0000000001234" to "圆通速递"),
            listOf("单号 JT5000000001234 已发货") to ("JT5000000001234" to "极兔速递"),
            listOf("中通快递 · 78000000012345") to ("78000000012345" to "中通快递"),
            listOf("ZX000000001234") to ("ZX000000001234" to ""),
            listOf("JDVA00000012345") to ("JDVA00000012345" to "京东快递"),
            listOf("DPK300000012345") to ("DPK300000012345" to "德邦快递"),
            listOf("EB100000001CN") to ("EB100000001CN" to "邮政快递"),
            listOf("发你单号了", "770000000123456") to ("770000000123456" to ""),
            listOf("韵达快递 - 460000000123456") to ("460000000123456" to "韵达快递"),
        )
        for ((input, expected) in cases) {
            val res = ScreenPickupParser.parse(linesOf(*input.toTypedArray()))
            assertEquals("Input=$input should yield 1 parcel", 1, res.parcels.size)
            assertEquals("Input=$input pickupCode must be empty", "", res.parcels[0].pickupCode)
            assertEquals("Input=$input trackingNo mismatch", expected.first, res.parcels[0].trackingNo)
            if (expected.second.isNotEmpty()) {
                assertEquals("Input=$input carrier mismatch", expected.second, res.parcels[0].carrier)
            }
            assertEquals("运输中", res.parcels[0].status)
        }
    }

    @Test
    fun capturesSmsPickupCodeWithTrackingWhileIgnoringAddressAndHotline() {
        val res = ScreenPickupParser.parse(
            linesOf(
                "【菜鸟驿站】您的圆通包裹YT0000000001234已到达示例路12-305号菜鸟驿站，",
                "请凭取件码12-3-4567及时取件，营业时间09:00-21:00，详询010-80000001。",
            )
        )
        assertEquals(1, res.parcels.size)
        val p = res.parcels[0]
        assertEquals("12-3-4567", p.pickupCode)
        assertEquals("YT0000000001234", p.trackingNo)
        assertEquals("圆通速递", p.carrier)
        assertEquals("待取件", p.status)
        assertTrue(p.stationName.contains("菜鸟驿站"))
    }

    @Test
    fun capturesStandaloneStationCardsWithoutExplicitKeyword() {
        val res = ScreenPickupParser.parse(
            linesOf(
                "12 - 3 - 4567",
                "示例小区多多驿站",
                "圆通快递 · 尾号 8888 · YT0000000005678",
                "待取件 11-12 23:37",
                "34-2-8901",
                "示例小区多多驿站",
                "韵达快递 · 460000000654321",
                "已取件 11-12 23:36",
            )
        )
        assertEquals(2, res.parcels.size)
        assertEquals("12-3-4567", res.parcels[0].pickupCode)
        assertEquals("YT0000000005678", res.parcels[0].trackingNo)
        assertEquals("待取件", res.parcels[0].status)
        assertEquals("34-2-8901", res.parcels[1].pickupCode)
        assertEquals("460000000654321", res.parcels[1].trackingNo)
        assertEquals("已取件", res.parcels[1].status)
    }

    @Test
    fun capturesTwoPartShelfCodesOnlyInPickupContext() {
        val valid = ScreenPickupParser.parse(
            linesOf(
                "示例家园菜鸟驿站",
                "12-3456",
                "待取件",
            )
        )
        assertEquals(1, valid.parcels.size)
        assertEquals("12-3456", valid.parcels[0].pickupCode)

        val validLetter = ScreenPickupParser.parse(
            linesOf(
                "兔喜生活快递超市",
                "A2-108",
                "未取件",
            )
        )
        assertEquals(1, validLetter.parcels.size)
        assertEquals("A2-108", validLetter.parcels[0].pickupCode)

        val noise = ScreenPickupParser.parse(
            linesOf(
                "我的订单",
                "中通快递 运输中",
                "满200-100 券 12-3456元",
                "型号 A2-108",
            )
        )
        assertEquals(0, noise.parcels.size)
    }

    @Test
    fun distinguishesBankOtpFromLockerVerifyCode() {
        val bank = ScreenPickupParser.parse(
            linesOf("【示例银行】您的登录验证码：654321，切勿泄露给他人，快递交易请确认本人操作。")
        )
        assertEquals(0, bank.parcels.size)

        val locker = ScreenPickupParser.parse(
            linesOf("【丰巢快递柜】您的包裹已入柜，请凭验证码 654321 前往丰巢快递柜取件。")
        )
        assertEquals(1, locker.parcels.size)
        assertEquals("654321", locker.parcels[0].pickupCode)
    }

    @Test
    fun separatesOutboundBarcodesFromPickupAndTracking() {
        val cn = ScreenPickupParser.parse(
            linesOf("菜鸟身份码", "CS10000000000000001A", "25分钟有效")
        )
        assertEquals("CS10000000000000001A", cn.cainiaoOutboundCode)
        assertEquals(0, cn.parcels.size)

        val pdd = ScreenPickupParser.parse(
            linesOf("拼多多身份码", "dd100000000000000000000000001")
        )
        assertEquals("dd100000000000000000000000001", pdd.pddOutboundCode)
        assertEquals(0, pdd.parcels.size)
    }

    @Test
    fun rejectsHyphenNoiseEvenInsideStationPickupScreen() {
        val res = ScreenPickupParser.parse(
            linesOf(
                "示例花园菜鸟驿站 待取件",
                "收货地址：示例花园小区 5-1-302室",
                "示例路12-305号 门面",
                "营业时间 08:30-21:30 预计 11-15",
                "2025-11-12 14:20:05",
                "25-11-12",
                "客服电话 010-80000001 / 400-800-0001 / 138-0013-8000",
                "领券满200-100 运费10-20元",
                "运单号：YT0000000009999",
            )
        )
        assertEquals(1, res.parcels.size)
        assertEquals("", res.parcels[0].pickupCode)
        assertEquals("YT0000000009999", res.parcels[0].trackingNo)
    }

    @Test
    fun capturesMixedPickupAndSeparateInTransitTracking() {
        val res = ScreenPickupParser.parse(
            linesOf(
                "示例小区菜鸟驿站",
                "取件码",
                "8472 9103",
                "圆通快递 YT0000000001111",
                "待取件",
                "韵达快递 460000000222222 运输中",
            )
        )
        assertEquals(2, res.parcels.size)
        assertEquals("84729103", res.parcels[0].pickupCode)
        assertEquals("YT0000000001111", res.parcels[0].trackingNo)
        assertEquals("", res.parcels[1].pickupCode)
        assertEquals("460000000222222", res.parcels[1].trackingNo)
        assertEquals("运输中", res.parcels[1].status)
    }

    @Test
    fun capturesMultipleStandaloneTrackingCardsWithDistinctStatuses() {
        val res = ScreenPickupParser.parse(
            linesOf(
                "韵达快递 · 460000000111111 运输中",
                "11-12 23:36",
                "中通快递 · 78000000022222 已签收",
                "11-12 22:25",
            )
        )
        assertEquals(2, res.parcels.size)
        assertEquals("", res.parcels[0].pickupCode)
        assertEquals("460000000111111", res.parcels[0].trackingNo)
        assertEquals("运输中", res.parcels[0].status)
        assertEquals("", res.parcels[1].pickupCode)
        assertEquals("78000000022222", res.parcels[1].trackingNo)
        assertEquals("已取件", res.parcels[1].status)
    }
}
