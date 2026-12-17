package com.trex.atr

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

/** خطای HTTP با کد و بخشی از متن پاسخ سرور. */
class HttpException(val code: Int, val body: String) : Exception("HTTP $code")

/** درخواست HTTP ساده بدون کتابخانه اضافه. */
object Http {
    /** قابل تعویض برای تست. */
    var transport: (String, Map<String, String>) -> String = { url, headers -> realGet(url, headers) }

    fun get(url: String, headers: Map<String, String> = emptyMap()): String = transport(url, headers)

    private fun realGet(url: String, headers: Map<String, String>): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            conn.requestMethod = "GET"
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            val code = conn.responseCode
            if (code in 200..299) {
                return conn.inputStream.bufferedReader().use { it.readText() }
            }
            val text = try {
                conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
            } catch (e: IOException) {
                ""
            }
            throw HttpException(code, text.take(200))
        } finally {
            conn.disconnect()
        }
    }

    fun describe(code: Int): String = when (code) {
        401, 403 -> "دسترسی رد شد (کد $code). توکن یا محدودیت منطقه‌ای را بررسی کنید."
        404 -> "نماد یا آدرس پیدا نشد (کد 404)."
        429 -> "تعداد درخواست‌ها زیاد است (کد 429). کمی صبر کنید."
        else -> "خطای سرور (کد $code)."
    }
}

/** خروجی همه منابع: لیست کندل‌ها از جدیدترین به قدیمی‌ترین. */
object Oanda {
    fun candles(symbol: Symbol, tf: Tf, s: Settings): List<Candle> {
        if (s.oandaToken.isBlank()) {
            throw DataException("توکن OANDA وارد نشده. از ⚙ تنظیمات وارد کنید یا منبع را Yahoo بگذارید.")
        }
        val host = if (s.oandaPractice) "api-fxpractice.oanda.com" else "api-fxtrade.oanda.com"
        val count = if (tf.isMonthly) 70 else 300
        // price=B یعنی کندل‌های Bid، مثل چارت پیش‌فرض متاتریدر
        val url = "https://$host/v3/instruments/${symbol.oanda}/candles" +
            "?price=B&granularity=${tf.oanda}&count=$count"
        val body = try {
            Http.get(
                url,
                mapOf(
                    "Authorization" to "Bearer ${s.oandaToken.trim()}",
                    "Accept-Datetime-Format" to "RFC3339"
                )
            )
        } catch (e: HttpException) {
            throw DataException(Http.describe(e.code))
        }
        val arr = JSONObject(body).getJSONArray("candles")
        val out = ArrayList<Candle>(arr.length())
        // پاسخ OANDA از قدیمی به جدید است؛ برعکس می‌کنیم. کندل ناقص (فعلی) هم شامل است.
        for (i in arr.length() - 1 downTo 0) {
            val bid = arr.getJSONObject(i).getJSONObject("bid")
            out.add(
                Candle(
                    high = bid.getString("h").toDouble(),
                    low = bid.getString("l").toDouble(),
                    close = bid.getString("c").toDouble()
                )
            )
        }
        return out
    }
}

object Yahoo {
    private val HOSTS = listOf("query1.finance.yahoo.com", "query2.finance.yahoo.com")
    private const val UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/124.0 Mobile Safari/537.36"

    private class Bar(val ts: Long, val high: Double, val low: Double, val close: Double)

    class Found(val ticker: String, val candles: List<Candle>)

    /**
     * نمادهای هر دارایی را به ترتیب امتحان می‌کند. اگر همه شکست خوردند،
     * پیام خطا دقیقاً می‌گوید کدام نماد با چه کدی شکست خورد.
     */
    fun candles(symbol: Symbol, tf: Tf, need: Int): Found {
        val problems = ArrayList<String>()
        for (ticker in symbol.yahoo) {
            for (host in HOSTS) {
                try {
                    val c = fetch(host, ticker, tf)
                    if (c.size >= need) return Found(ticker, c)
                    problems.add("$ticker: فقط ${c.size} کندل")
                    break // سرور دیگر هم همین‌قدر تاریخچه می‌دهد
                } catch (e: HttpException) {
                    problems.add("$ticker: کد ${e.code}")
                    if (e.code == 404) break // سرور دوم هم همین جواب را می‌دهد
                } catch (e: DataException) {
                    problems.add("$ticker: ${e.message}")
                    break
                } catch (e: JSONException) {
                    problems.add("$ticker: پاسخ نامعتبر")
                    break
                }
                // IOException (قطع اینترنت) عمداً گرفته نمی‌شود تا به رابط برسد
            }
        }
        throw DataException(
            "Yahoo برای ${symbol.code} ${tf.label} داده نداد. " + problems.joinToString(" | ")
        )
    }

    private fun fetch(host: String, ticker: String, tf: Tf): List<Candle> {
        // علامت ^ باید کدگذاری شود؛ علامت = در مسیر مشکلی ندارد
        val path = ticker.replace("^", "%5E")
        val url = "https://$host/v8/finance/chart/$path" +
            "?interval=${tf.yahooInterval}&range=${tf.yahooRange}&includePrePost=false"
        val body = Http.get(url, mapOf("User-Agent" to UA, "Accept" to "application/json"))

        val result = JSONObject(body).getJSONObject("chart").optJSONArray("result")
        if (result == null || result.length() == 0) {
            throw DataException("بدون نتیجه")
        }
        val r = result.getJSONObject(0)
        val ts = r.optJSONArray("timestamp") ?: throw DataException("بدون تاریخچه")
        val q = r.getJSONObject("indicators").getJSONArray("quote").getJSONObject(0)
        val highs = q.getJSONArray("high")
        val lows = q.getJSONArray("low")
        val closes = q.getJSONArray("close")

        // ترتیب صعودی (قدیمی → جدید)؛ ردیف‌های null حذف می‌شوند
        val bars = ArrayList<Bar>(ts.length())
        for (i in 0 until ts.length()) {
            if (highs.isNull(i) || lows.isNull(i) || closes.isNull(i)) continue
            bars.add(Bar(ts.getLong(i), highs.getDouble(i), lows.getDouble(i), closes.getDouble(i)))
        }

        val merged = if (tf.aggregateH4) aggregateH4(bars) else bars
        val out = ArrayList<Candle>(merged.size)
        for (i in merged.size - 1 downTo 0) {
            val b = merged[i]
            out.add(Candle(b.high, b.low, b.close))
        }
        return out
    }

    /** ساخت H4 از کندل‌های H1؛ مرز کندل‌ها نسبت به ساعت ۱۷:۰۰ نیویورک (مثل OANDA و اکثر بروکرها). */
    private fun aggregateH4(bars: List<Bar>): List<Bar> {
        val ny = ZoneId.of("America/New_York")
        val out = ArrayList<Bar>()
        var curKey = Long.MIN_VALUE
        var hi = 0.0
        var lo = 0.0
        var cl = 0.0
        var t0 = 0L
        for (b in bars) {
            val offset = ny.rules.getOffset(Instant.ofEpochSecond(b.ts)).totalSeconds
            val shifted = b.ts + offset - 17 * 3600
            val key = Math.floorDiv(shifted, 4 * 3600L)
            if (key != curKey) {
                if (curKey != Long.MIN_VALUE) out.add(Bar(t0, hi, lo, cl))
                curKey = key
                t0 = b.ts
                hi = b.high
                lo = b.low
            } else {
                if (b.high > hi) hi = b.high
                if (b.low < lo) lo = b.low
            }
            cl = b.close
        }
        if (curKey != Long.MIN_VALUE) out.add(Bar(t0, hi, lo, cl))
        return out
    }
}

object Repository {
    /** عدد نهایی اندیکاتور را برای نماد و تایم‌فریم انتخاب‌شده حساب می‌کند. */
    fun compute(symbol: Symbol, tf: Tf, s: Settings): AtrResult {
        val need = TrexAtr.requiredCandles(tf.isMonthly)
        val digits = if (symbol == Symbol.GOLD) s.goldDigits else s.dowDigits

        return when (s.source) {
            Source.OANDA -> {
                val candles = Oanda.candles(symbol, tf, s)
                if (candles.size < need) {
                    throw DataException(
                        String.format(Locale.US, "تاریخچه کافی نیست (%d کندل از %d).", candles.size, need)
                    )
                }
                AtrResult(
                    TrexAtr.displayValue(candles, tf.isMonthly, digits),
                    "OANDA: ${symbol.oanda}"
                )
            }
            Source.YAHOO -> {
                val found = Yahoo.candles(symbol, tf, need)
                AtrResult(
                    TrexAtr.displayValue(found.candles, tf.isMonthly, digits),
                    "Yahoo: ${found.ticker}"
                )
            }
        }
    }
}
