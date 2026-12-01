package com.aistudio.solbot.engine.gmgn

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs

/**
 * Defensive parser mapping GMGN internal REST & WebSocket JSON payloads
 * into the 7 categories of [TokenAnalysisResult].
 */
object GmgnJsonAnalystParser {

    /**
     * Parses the combined JSON payload produced by `window.analyzeTokenInstant(ca)`
     * containing parallel responses for { info, security, kline, holders, traders }.
     */
    fun parseInstantCombinedResult(
        current: TokenAnalysisResult,
        combinedJson: String
    ): TokenAnalysisResult {
        val trimmed = combinedJson.trim()
        if (!trimmed.startsWith("{")) return current

        return try {
            val root = JSONObject(trimmed)
            var updated = current
            val ca = root.optString("ca", current.contractAddress).ifBlank { current.contractAddress }
            if (ca.isNotBlank() && updated.contractAddress.isBlank()) {
                updated = updated.copy(contractAddress = ca)
            }

            val statusArray = root.optJSONArray("endpointStatuses")
            fun capturedUrl(key: String, fallback: String): String {
                for (i in 0 until (statusArray?.length() ?: 0)) {
                    val status = statusArray?.optJSONObject(i) ?: continue
                    if (status.optString("key") == key) {
                        status.optString("url").takeIf { it.isNotBlank() }?.let { return it }
                    }
                }
                return fallback
            }
            val sectionHints = listOf(
                "info" to capturedUrl("info", "https://gmgn.ai/sol/token/$ca"),
                "security" to capturedUrl("security", "https://gmgn.ai/sol/token/$ca"),
                "kline" to capturedUrl("kline", "https://gmgn.ai/sol/token/$ca"),
                "holders" to capturedUrl("holders", "https://gmgn.ai/sol/token/$ca"),
                "traders" to capturedUrl("traders", "https://gmgn.ai/sol/token/$ca"),
                "stream" to root.optString("streamUrl", "wss://gmgn.ai/stream")
            )

            for ((key, urlHint) in sectionHints) {
                if (!root.has(key) || root.isNull(key)) continue
                val sectionValue = root.opt(key) ?: continue
                val sectionJson = when (sectionValue) {
                    is JSONObject -> sectionValue.toString()
                    is JSONArray -> sectionValue.toString()
                    else -> continue
                }
                val prevPrice = updated.info.price
                updated = parseAndMerge(
                    current = updated,
                    url = urlHint,
                    rawJson = sectionJson,
                    previousPrice = prevPrice
                )
            }

            // GMGN Pulse-style: parse every captured network response using its actual URL.
            val captures = root.optJSONArray("captures")
            for (i in 0 until (captures?.length() ?: 0)) {
                val capture = captures?.optJSONObject(i) ?: continue
                val url = capture.optString("url", "")
                val body = capture.optString("body", "")
                if (url.isBlank() || body.isBlank()) continue
                if (capture.optInt("status", 0) !in 200..299 &&
                    !url.startsWith("ws://") && !url.startsWith("wss://")) continue
                val prevPrice = updated.info.price
                updated = parseAndMerge(
                    current = updated,
                    url = url,
                    rawJson = body,
                    previousPrice = prevPrice
                )
            }

            val parsedStatuses = parseEndpointStatuses(root, ca)
            updated.copy(
                isAnalyzing = false,
                lastUpdatedAt = System.currentTimeMillis(),
                endpointStatuses = if (parsedStatuses.isNotEmpty()) parsedStatuses else updated.endpointStatuses
            )
        } catch (_: Exception) {
            current.copy(isAnalyzing = false)
        }
    }

    fun parseEndpointStatuses(root: JSONObject, ca: String): List<EndpointFetchStatus> {
        val arr = root.optJSONArray("endpointStatuses") ?: return emptyList()
        val list = mutableListOf<EndpointFetchStatus>()
        for (i in 0 until arr.length()) {
            val st = arr.optJSONObject(i) ?: continue
            val key = st.optString("key", "api")
            val label = st.optString("label", key.replaceFirstChar { it.uppercase() })
            val url = st.optString("url", "")
            val status = st.optInt("status", -1)
            val ok = st.optBoolean("ok", status in 200..299)
            val hasData = st.optBoolean("hasData", ok && root.opt(key) != null)
            val preview = st.optString("rawText", "").ifBlank {
                root.opt(key)?.toString() ?: st.optString("error", "")
            }
            list.add(
                EndpointFetchStatus(
                    key = key,
                    label = label,
                    url = url,
                    httpStatus = status,
                    ok = ok,
                    hasData = hasData,
                    responsePreview = preview,
                    contractAddress = ca
                )
            )
        }
        return list
    }

    fun parseAndMerge(
        current: TokenAnalysisResult,
        url: String,
        rawJson: String,
        previousPrice: Double
    ): TokenAnalysisResult {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return current

        val rootObj: JSONObject?
        val rootArr: JSONArray?
        try {
            if (trimmed.startsWith("{")) {
                rootObj = JSONObject(trimmed)
                rootArr = null
            } else if (trimmed.startsWith("[")) {
                rootObj = null
                rootArr = JSONArray(trimmed)
            } else {
                return current
            }
        } catch (_: Exception) {
            return current
        }

        if (rootObj != null && rootObj.optBoolean("wsBinaryDiagnostic", false)) {
            return current
        }

        val lowerUrl = url.lowercase(Locale.US)
        var nextInfo = current.info
        var nextPool = current.pool
        var nextSecurity = current.security
        var nextKline = current.kline
        val nextSignals = current.signals.toMutableList()
        var nextHolders = current.holders
        var nextTraders = current.traders

        val allObjects = collectAllObjects(rootObj, rootArr)

        // 1. TokenInfo extraction
        val infoObj = selectTokenInfoObject(allObjects, lowerUrl)
        if (infoObj != null) {
            nextInfo = mergeTokenInfo(nextInfo, infoObj)
        }

        // 2. TokenPool extraction
        val poolObj = selectPoolObject(allObjects, lowerUrl)
        if (poolObj != null) {
            nextPool = mergeTokenPool(nextPool, poolObj, nextInfo.liquidity)
        }

        // 3. TokenSecurity extraction
        val securityObj = selectSecurityObject(allObjects, lowerUrl)
        if (securityObj != null) {
            nextSecurity = mergeTokenSecurity(nextSecurity, securityObj)
        }

        // 4. MarketKline extraction (candlestick OHLCV)
        val parsedCandles = extractCandles(rootObj, rootArr, allObjects, lowerUrl)
        if (parsedCandles.isNotEmpty()) {
            val mergedCandles = (nextKline.candles + parsedCandles)
                .associateBy { it.timestamp }
                .values
                .sortedBy { it.timestamp }
                .takeLast(200)
            nextKline = MarketKline(mergedCandles)
        }

        // 5. TokenHolders extraction (Sniper / Bundler / Insider / Smart Money)
        val parsedHolders = extractHolders(allObjects, lowerUrl)
        if (parsedHolders.isNotEmpty()) {
            nextHolders = mergeHolders(nextHolders, parsedHolders)
        }

        // 6. TokenTraders extraction (Realized & Unrealized PnL)
        val parsedTraders = extractTraders(allObjects, lowerUrl)
        if (parsedTraders.isNotEmpty()) {
            nextTraders = mergeTraders(nextTraders, parsedTraders)
        }

        // 7. MarketSignal extraction (SMART_MONEY_BUY, LARGE_BUY > $500, PRICE_SPIKE)
        val incomingSignals = extractSignals(
            allObjects = allObjects,
            lowerUrl = lowerUrl,
            previousPrice = previousPrice,
            latestPrice = nextInfo.price,
            latestKline = nextKline
        )
        if (incomingSignals.isNotEmpty()) {
            val existingIds = nextSignals.mapTo(HashSet()) { it.id }
            for (sig in incomingSignals) {
                if (existingIds.add(sig.id)) {
                    nextSignals.add(0, sig)
                }
            }
        }

        return current.copy(
            info = nextInfo,
            pool = nextPool,
            security = nextSecurity,
            kline = nextKline,
            signals = nextSignals.take(100),
            holders = nextHolders,
            traders = nextTraders,
            lastUpdatedAt = System.currentTimeMillis()
        )
    }

    fun isFrontpageListEndpoint(url: String): Boolean {
        val lower = url.lowercase(Locale.US)
        return lower.contains("trenches") ||
            lower.contains("/rank/") ||
            lower.contains("/rank?") ||
            lower.contains("pump_rank") ||
            lower.contains("new_pair") ||
            lower.contains("new_creation") ||
            lower.contains("hot_token") ||
            lower.contains("featured") ||
            lower.contains("/pairs")
    }

    fun isTokenDetailEndpoint(url: String): Boolean {
        if (isFrontpageListEndpoint(url)) return false
        val lower = url.lowercase(Locale.US)
        return lower.contains("/tokens/") ||
            lower.contains("token_info") ||
            lower.contains("token_stat") ||
            lower.contains("mutil_window") ||
            lower.contains("token_holder") ||
            lower.contains("top_holders") ||
            lower.contains("token_trader") ||
            lower.contains("top_traders") ||
            lower.contains("security") ||
            lower.contains("kline") ||
            lower.contains("candle") ||
            lower.contains("token_activity") ||
            lower.contains("pool")
    }

    fun classifySourceType(url: String): String {
        val lower = url.lowercase(Locale.US)
        return when {
            lower.startsWith("ws://") || lower.startsWith("wss://") -> "WS"
            else -> "API"
        }
    }

    fun summarizeEndpoint(url: String): String {
        val lower = url.lowercase(Locale.US)
        return when {
            lower.startsWith("ws://") || lower.startsWith("wss://") -> "WebSocket Stream"
            lower.contains("kline") || lower.contains("candle") || lower.contains("ohlc") -> "Market Kline"
            lower.contains("holder") -> "Token Holders"
            lower.contains("trader") || lower.contains("profit") -> "Top Traders"
            lower.contains("security") || lower.contains("rug") -> "Security Check"
            lower.contains("pool") || lower.contains("pair") -> "Pool & Liquidity"
            lower.contains("trade") || lower.contains("activity") || lower.contains("swap") -> "Live Trades"
            lower.contains("trenches") || lower.contains("rank") -> "GMGN Frontpage (Ignored)"
            lower.contains("token") || lower.contains("stat") || lower.contains("mutil_window") -> "Token Info"
            else -> "JSON / HTTP Payload"
        }
    }

    private fun collectAllObjects(rootObj: JSONObject?, rootArr: JSONArray?): List<Pair<String, JSONObject>> {
        val out = mutableListOf<Pair<String, JSONObject>>()
        if (rootObj != null) walkObj(rootObj, "", 0, out)
        if (rootArr != null) walkArr(rootArr, "", 0, out)
        return out
    }

    private fun walkObj(
        obj: JSONObject,
        path: String,
        depth: Int,
        out: MutableList<Pair<String, JSONObject>>
    ) {
        if (depth > 7 || out.size > 400) return
        out.add(path to obj)
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (obj.isNull(k)) continue
            val v = obj.opt(k) ?: continue
            val nextPath = if (path.isEmpty()) k else "$path.$k"
            when (v) {
                is JSONObject -> walkObj(v, nextPath, depth + 1, out)
                is JSONArray -> walkArr(v, nextPath, depth + 1, out)
                is String -> {
                    val s = v.trim()
                    if (s.startsWith("{")) {
                        try { walkObj(JSONObject(s), nextPath, depth + 1, out) } catch (_: Exception) {}
                    } else if (s.startsWith("[")) {
                        try { walkArr(JSONArray(s), nextPath, depth + 1, out) } catch (_: Exception) {}
                    }
                }
            }
        }
    }

    private fun walkArr(
        arr: JSONArray,
        path: String,
        depth: Int,
        out: MutableList<Pair<String, JSONObject>>
    ) {
        if (depth > 7 || out.size > 400) return
        for (i in 0 until arr.length()) {
            when (val item = arr.opt(i)) {
                is JSONObject -> walkObj(item, path, depth + 1, out)
                is JSONArray -> walkArr(item, path, depth + 1, out)
            }
        }
    }

    private fun selectTokenInfoObject(
        objects: List<Pair<String, JSONObject>>,
        lowerUrl: String
    ): JSONObject? {
        return objects
            .filter { (path, obj) ->
                val p = path.lowercase(Locale.US)
                val hasTokenMetrics = obj.has("price") || obj.has("liquidity") ||
                    obj.has("total_supply") || obj.has("holder_count") || obj.has("volume_24h") ||
                    obj.has("volume_1h") || obj.has("market_cap")
                hasTokenMetrics && (
                    p.endsWith("token") ||
                        p.endsWith("token_info") ||
                        p.endsWith("price") ||
                        p.endsWith("stat") ||
                        p.endsWith("data") ||
                        p.isEmpty() ||
                        lowerUrl.contains("token") ||
                        lowerUrl.contains("mutil_window")
                    )
            }
            .maxByOrNull { (_, obj) ->
                var score = 0
                if (obj.has("price")) score += 2
                if (obj.has("liquidity")) score += 2
                if (obj.has("total_supply") || obj.has("totalSupply")) score += 2
                if (obj.has("volume_24h") || obj.has("volume_1h") || obj.has("volume")) score += 1
                if (obj.has("holder_count") || obj.has("holders")) score += 1
                if (obj.has("creator") || obj.has("dev_address") || obj.has("creator_address")) score += 1
                score
            }?.second
    }

    private fun mergeTokenInfo(current: TokenInfo, obj: JSONObject): TokenInfo {
        val symbol = optText(obj, listOf("symbol", "base_symbol", "token_symbol")).ifBlank { current.symbol }
        val name = optText(obj, listOf("name", "base_name", "token_name")).ifBlank { current.name }
        val nestedPriceObj = obj.optJSONObject("price")
        val directPrice = optNum(obj, listOf("price", "price_usd", "usd_price", "price_1m"))
            .takeIf { it > 0.0 }
            ?: nestedPriceObj?.let { optNum(it, listOf("price", "price_usd", "usd_price")) }?.takeIf { it > 0.0 }
            ?: current.price
        val liquidity = optNum(obj, listOf("liquidity", "liq", "liquidity_usd", "pool_liquidity")).takeIf { it > 0.0 } ?: current.liquidity
        val totalSupply = optNum(obj, listOf("total_supply", "totalSupply", "supply")).takeIf { it > 0.0 } ?: current.totalSupply
        val marketCapUsd = optNum(obj, listOf("market_cap", "market_cap_usd", "fdv", "fully_diluted_valuation")).takeIf { it > 0.0 } ?: current.marketCapUsd
        val volume24h = optNum(obj, listOf("volume_24h", "vol_24h", "volume", "volume_1h"))
            .takeIf { it > 0.0 }
            ?: nestedPriceObj?.let { optNum(it, listOf("volume_24h", "volume_1h", "volume")) }?.takeIf { it > 0.0 }
            ?: current.volume24h
        val buys = optWhole(obj, listOf("buys", "buys_24h", "buy_count", "buys_1h"))
            .takeIf { it > 0 }
            ?: nestedPriceObj?.let { optWhole(it, listOf("buys_24h", "buys_1h", "buys")) }?.takeIf { it > 0 }
            ?: current.buysCount
        val sells = optWhole(obj, listOf("sells", "sells_24h", "sell_count", "sells_1h"))
            .takeIf { it > 0 }
            ?: nestedPriceObj?.let { optWhole(it, listOf("sells_24h", "sells_1h", "sells")) }?.takeIf { it > 0 }
            ?: current.sellsCount
        val holders = optWhole(obj, listOf("holder_count", "holders", "total_holders")).takeIf { it > 0 } ?: current.holderCount
        val devAddress = optText(obj, listOf("dev_address", "creator_address", "creator", "deployer")).ifBlank { current.devAddress }
        val rawDevPct = optNum(
            obj,
            listOf(
                "dev_holding_percent",
                "creator_token_balance_ratio",
                "dev_hold_ratio",
                "creator_balance_rate",
                "dev_team_hold_rate",
                "dev_percent"
            )
        )
        val devHoldingPct = if (rawDevPct >= 0.0 && (obj.has("dev_holding_percent") || obj.has("creator_token_balance_ratio") || obj.has("dev_hold_ratio") || obj.has("creator_balance_rate") || obj.has("dev_team_hold_rate") || obj.has("dev_percent"))) {
            normalizePercent(rawDevPct)
        } else {
            current.devHoldingPercent
        }
        val price = directPrice

        return current.copy(
            symbol = symbol,
            name = name,
            price = price,
            liquidity = liquidity,
            totalSupply = totalSupply,
            marketCapUsd = marketCapUsd,
            volume24h = volume24h,
            buysCount = buys,
            sellsCount = sells,
            holderCount = holders,
            devAddress = devAddress,
            devHoldingPercent = devHoldingPct,
            devHoldingDataKnown = current.devHoldingDataKnown || listOf("dev_holding_percent", "creator_token_balance_ratio", "dev_hold_ratio", "creator_balance_rate", "dev_team_hold_rate", "dev_percent").any { obj.has(it) }
        )
    }

    private fun selectPoolObject(
        objects: List<Pair<String, JSONObject>>,
        lowerUrl: String
    ): JSONObject? {
        return objects
            .filter { (path, obj) ->
                val p = path.lowercase(Locale.US)
                obj.has("pool_address") || obj.has("pair_address") ||
                    obj.has("base_reserve") || obj.has("quote_reserve") ||
                    ((p.contains("pool") || p.contains("pair") || lowerUrl.contains("pool")) &&
                        (obj.has("dex") || obj.has("dex_name") || obj.has("exchange") || obj.has("liquidity")))
            }
            .maxByOrNull { (_, obj) ->
                var score = 0
                if (obj.has("pool_address") || obj.has("pair_address")) score += 3
                if (obj.has("base_reserve") || obj.has("quote_reserve")) score += 2
                if (obj.has("dex") || obj.has("dex_name") || obj.has("exchange")) score += 2
                score
            }?.second
    }

    private fun mergeTokenPool(current: TokenPool, obj: JSONObject, fallbackLiquidity: Double): TokenPool {
        val poolAddr = optText(obj, listOf("pool_address", "pair_address", "pool", "address")).ifBlank { current.poolAddress }
        val rawDex = optText(obj, listOf("dex_name", "dex", "exchange", "pool_type", "launchpad"))
        val dexName = when {
            rawDex.contains("pumpswap", ignoreCase = true) || rawDex.contains("pump_swap", ignoreCase = true) -> "PumpSwap"
            rawDex.contains("raydium", ignoreCase = true) -> "Raydium"
            rawDex.contains("meteora", ignoreCase = true) -> "Meteora"
            rawDex.contains("orca", ignoreCase = true) -> "Orca"
            rawDex.contains("pump", ignoreCase = true) -> "Pump.fun"
            rawDex.isNotBlank() -> rawDex
            else -> current.dexName
        }
        val baseReserve = optNum(obj, listOf("base_reserve", "token_reserve", "base_amount")).takeIf { it > 0.0 } ?: current.baseReserve
        val quoteReserve = optNum(obj, listOf("quote_reserve", "sol_reserve", "quote_amount")).takeIf { it > 0.0 } ?: current.quoteReserve
        val depthUsd = optNum(obj, listOf("liquidity_depth_usd", "liquidity", "pool_liquidity", "liq_usd"))
            .takeIf { it > 0.0 } ?: if (current.liquidityDepthUsd > 0.0) current.liquidityDepthUsd else fallbackLiquidity

        return current.copy(
            poolAddress = poolAddr,
            dexName = dexName,
            baseReserve = baseReserve,
            quoteReserve = quoteReserve,
            liquidityDepthUsd = depthUsd
        )
    }

    private fun selectSecurityObject(
        objects: List<Pair<String, JSONObject>>,
        lowerUrl: String
    ): JSONObject? {
        return objects
            .filter { (path, obj) ->
                val p = path.lowercase(Locale.US)
                p.contains("security") || p.contains("rug") || lowerUrl.contains("security") ||
                    obj.has("rug_ratio") || obj.has("top_10_holder_rate") ||
                    obj.has("top10_holder_percent") || obj.has("renounced_mint") ||
                    obj.has("is_mintable") || obj.has("burn_ratio")
            }
            .maxByOrNull { (_, obj) ->
                var score = 0
                if (obj.has("rug_ratio") || obj.has("rug_score")) score += 2
                if (obj.has("top_10_holder_rate") || obj.has("top10_holder_percent")) score += 2
                if (obj.has("is_mintable") || obj.has("renounced_mint")) score += 2
                if (obj.has("is_lp_burned") || obj.has("burn_ratio")) score += 2
                score
            }?.second
    }

    private fun mergeTokenSecurity(current: TokenSecurity, obj: JSONObject): TokenSecurity {
        val rawRug = optNum(obj, listOf("rug_ratio", "rug_score", "rug_rate"))
        val rugRatio = if (rawRug >= 0.0 && (obj.has("rug_ratio") || obj.has("rug_score") || obj.has("rug_rate"))) {
            normalizePercent(rawRug)
        } else {
            current.rugRatio
        }

        val rawTop10 = optNum(obj, listOf("top10_holder_percent", "top_10_holder_rate", "top_10_rate", "top10_rate"))
        val top10Pct = if (rawTop10 >= 0.0 && (obj.has("top10_holder_percent") || obj.has("top_10_holder_rate") || obj.has("top_10_rate") || obj.has("top10_rate"))) {
            normalizePercent(rawTop10)
        } else {
            current.top10HolderPercent
        }

        val devRiskStatus = optText(obj, listOf("dev_risk_status", "dev_action", "creator_status", "rug_status"))
            .ifBlank { current.devRiskStatus }

        val isMintable = when {
            hasBooleanValue(obj, "is_mintable") -> optBool(obj, "is_mintable", current.isMintable)
            hasNonBlankText(obj, "mint_authority") -> true
            hasBooleanValue(obj, "renounced_mint") -> !optBool(obj, "renounced_mint", true)
            else -> current.isMintable
        }

        val isFreezable = when {
            hasBooleanValue(obj, "is_freezable") -> optBool(obj, "is_freezable", current.isFreezable)
            hasBooleanValue(obj, "renounced_freeze_account") -> !optBool(obj, "renounced_freeze_account", true)
            else -> current.isFreezable
        }

        val burnRatio = optNum(obj, listOf("burn_ratio", "lp_burn_ratio"))
        val isLpBurned = when {
            obj.has("is_lp_burned") -> optBool(obj, "is_lp_burned", current.isLpBurned)
            obj.has("lp_burn") -> optBool(obj, "lp_burn", current.isLpBurned)
            obj.has("burn_status") -> optText(obj, listOf("burn_status")).contains("burn", ignoreCase = true)
            burnRatio > 0.0 -> burnRatio >= 0.9 || burnRatio >= 90.0
            else -> current.isLpBurned
        }

        return current.copy(
            rugRatio = rugRatio,
            top10HolderPercent = top10Pct,
            devRiskStatus = devRiskStatus,
            isMintable = isMintable,
            isFreezable = isFreezable,
            isLpBurned = isLpBurned,
            rugRatioKnown = current.rugRatioKnown || hasNumericValue(obj, listOf("rug_ratio", "rug_score", "rug_rate")),
            top10HolderDataKnown = current.top10HolderDataKnown || hasNumericValue(obj, listOf("top10_holder_percent", "top_10_holder_rate", "top_10_rate", "top10_rate")),
            mintAuthorityKnown = current.mintAuthorityKnown || hasBooleanValue(obj, "is_mintable") ||
                hasNonBlankText(obj, "mint_authority") || hasBooleanValue(obj, "renounced_mint"),
            freezeAuthorityKnown = current.freezeAuthorityKnown || hasBooleanValue(obj, "is_freezable") ||
                hasBooleanValue(obj, "renounced_freeze_account")
        )
    }

    private fun extractCandles(
        rootObj: JSONObject?,
        rootArr: JSONArray?,
        objects: List<Pair<String, JSONObject>>,
        lowerUrl: String
    ): List<Candle> {
        val candles = mutableListOf<Candle>()

        // Case A: Object-based candle items
        for ((path, obj) in objects) {
            val isKlineContext = path.contains("kline", ignoreCase = true) ||
                path.contains("candle", ignoreCase = true) ||
                path.contains("ohlc", ignoreCase = true) ||
                lowerUrl.contains("kline") ||
                lowerUrl.contains("candle")

            val hasOhlcKeys = (obj.has("open") || obj.has("o")) &&
                (obj.has("close") || obj.has("c")) &&
                (obj.has("high") || obj.has("h")) &&
                (obj.has("low") || obj.has("l"))

            if (hasOhlcKeys || (isKlineContext && obj.has("close") && obj.has("open"))) {
                val ts = normalizeTsMillis(optLongVal(obj, listOf("timestamp", "time", "t", "ts")))
                val o = optNum(obj, listOf("open", "o"))
                val h = optNum(obj, listOf("high", "h"))
                val l = optNum(obj, listOf("low", "l"))
                val c = optNum(obj, listOf("close", "c"))
                val v = optNum(obj, listOf("volume", "v", "vol")).coerceAtLeast(0.0)
                if (ts > 0L && o > 0.0 && c > 0.0) {
                    candles.add(
                        Candle(
                            timestamp = ts,
                            open = o,
                            high = if (h > 0.0) h else maxOf(o, c),
                            low = if (l > 0.0) l else minOf(o, c),
                            close = c,
                            volume = v
                        )
                    )
                }
            }
        }

        // Case B: Compact array-of-arrays [[ts, o, h, l, c, v], ...]
        val arraySources = mutableListOf<JSONArray>()
        if (rootArr != null && (lowerUrl.contains("kline") || lowerUrl.contains("candle"))) {
            arraySources.add(rootArr)
        }
        for ((_, obj) in objects) {
            for (k in listOf("kline", "candles", "ohlcv", "bars", "list", "data")) {
                val arr = obj.optJSONArray(k)
                if (arr != null && arr.length() > 0 && arr.optJSONArray(0) != null) {
                    arraySources.add(arr)
                }
            }
        }
        for (arr in arraySources) {
            for (i in 0 until arr.length()) {
                val tuple = arr.optJSONArray(i) ?: continue
                if (tuple.length() < 5) continue
                val ts = normalizeTsMillis(tuple.optLong(0, 0L))
                val o = tuple.optDouble(1, 0.0)
                val h = tuple.optDouble(2, 0.0)
                val l = tuple.optDouble(3, 0.0)
                val c = tuple.optDouble(4, 0.0)
                val v = if (tuple.length() >= 6) tuple.optDouble(5, 0.0) else 0.0
                if (ts > 0L && o > 0.0 && c > 0.0) {
                    candles.add(Candle(ts, o, h, l, c, v))
                }
            }
        }

        return candles
    }

    private fun extractHolders(
        objects: List<Pair<String, JSONObject>>,
        lowerUrl: String
    ): List<TokenHolder> {
        val holders = mutableListOf<TokenHolder>()
        for ((path, obj) in objects) {
            val p = path.lowercase(Locale.US)
            val isHolderContext = p.contains("holder") || lowerUrl.contains("holder")
            val addr = optText(obj, listOf("address", "wallet_address", "owner", "holder_address"))
            val hasHolderFields = obj.has("amount_percentage") || obj.has("holding_percent") ||
                obj.has("is_sniper") || obj.has("is_bundler") || obj.has("is_insider") ||
                (isHolderContext && (obj.has("amount") || obj.has("balance") || obj.has("usd_value") || obj.has("ratio")))

            if (addr.length >= 20 && hasHolderFields && !obj.has("realized_profit") && !obj.has("realized_pnl")) {
                val tags = extractTagList(obj)
                val lowerTags = tags.map { it.lowercase(Locale.US) }

                val rawPct = optNum(obj, listOf("holding_percent", "amount_percentage", "percent", "ratio", "share"))
                val pct = if (rawPct > 0.0) normalizePercent(rawPct) else 0.0

                val isSniper = optBool(obj, "is_sniper", false) ||
                    optBool(obj, "sniper", false) ||
                    lowerTags.any { it.contains("sniper") }
                val isBundler = optBool(obj, "is_bundler", false) ||
                    optBool(obj, "bundler", false) ||
                    lowerTags.any { it.contains("bundler") || it.contains("bundle") }
                val isInsider = optBool(obj, "is_insider", false) ||
                    optBool(obj, "insider", false) ||
                    lowerTags.any { it.contains("insider") || it.contains("rat") }
                val isSmartMoney = optBool(obj, "is_smart_money", false) ||
                    optBool(obj, "smart_money", false) ||
                    lowerTags.any { it.contains("smart") }

                holders.add(
                    TokenHolder(
                        address = addr,
                        holdingPercent = pct,
                        amountTokens = optNum(obj, listOf("amount", "amount_cur", "balance", "token_amount")).coerceAtLeast(0.0),
                        amountUsd = optNum(obj, listOf("usd_value", "amount_usd", "value_usd")).coerceAtLeast(0.0),
                        isSniper = isSniper,
                        isBundler = isBundler,
                        isInsider = isInsider,
                        isSmartMoney = isSmartMoney,
                        tags = tags
                    )
                )
            }
        }
        return holders
    }

    private fun mergeHolders(existing: List<TokenHolder>, incoming: List<TokenHolder>): List<TokenHolder> {
        val map = LinkedHashMap<String, TokenHolder>()
        for (h in existing) map[h.address] = h
        for (h in incoming) map[h.address] = h
        return map.values.sortedByDescending { it.holdingPercent }.take(100)
    }

    private fun extractTraders(
        objects: List<Pair<String, JSONObject>>,
        lowerUrl: String
    ): List<TokenTrader> {
        val traders = mutableListOf<TokenTrader>()
        for ((path, obj) in objects) {
            val p = path.lowercase(Locale.US)
            val isTraderContext = p.contains("trader") || p.contains("profit") ||
                lowerUrl.contains("trader") || lowerUrl.contains("profit")
            val addr = optText(obj, listOf("address", "wallet_address", "maker", "trader_address"))
            val hasPnlFields = obj.has("realized_profit") || obj.has("realized_pnl") ||
                obj.has("unrealized_profit") || obj.has("unrealized_pnl") ||
                (isTraderContext && (obj.has("buy_volume_cur") || obj.has("buy_volume") || obj.has("total_buy_usd")))

            if (addr.length >= 20 && hasPnlFields) {
                val tags = extractTagList(obj).map { it.lowercase(Locale.US) }
                val isSmartMoney = optBool(obj, "is_smart_money", false) ||
                    optBool(obj, "smart_money", false) ||
                    tags.any { it.contains("smart") }

                traders.add(
                    TokenTrader(
                        address = addr,
                        realizedPnl = optSignedNum(obj, listOf("realized_pnl", "realized_profit", "pnl")),
                        unrealizedPnl = optSignedNum(obj, listOf("unrealized_pnl", "unrealized_profit")),
                        buyVolume = optNum(obj, listOf("buy_volume", "buy_volume_cur", "total_buy_usd", "buy_usd")).coerceAtLeast(0.0),
                        sellVolume = optNum(obj, listOf("sell_volume", "sell_volume_cur", "total_sell_usd", "sell_usd")).coerceAtLeast(0.0),
                        isSmartMoney = isSmartMoney,
                        txCount = optWhole(obj, listOf("tx_count", "total_trades", "total_trade", "trades")).coerceAtLeast(0)
                    )
                )
            }
        }
        return traders
    }

    private fun mergeTraders(existing: List<TokenTrader>, incoming: List<TokenTrader>): List<TokenTrader> {
        val map = LinkedHashMap<String, TokenTrader>()
        for (t in existing) map[t.address] = t
        for (t in incoming) map[t.address] = t
        return map.values.sortedByDescending { it.realizedPnl + it.unrealizedPnl }.take(100)
    }

    private fun extractSignals(
        allObjects: List<Pair<String, JSONObject>>,
        lowerUrl: String,
        previousPrice: Double,
        latestPrice: Double,
        latestKline: MarketKline
    ): List<MarketSignal> {
        val signals = mutableListOf<MarketSignal>()
        val now = System.currentTimeMillis()

        val isStreamOrActivity = lowerUrl.startsWith("ws://") || lowerUrl.startsWith("wss://") ||
            lowerUrl.contains("trade") || lowerUrl.contains("activity") ||
            lowerUrl.contains("swap") || lowerUrl.contains("signal")

        for ((path, obj) in allObjects) {
            val side = optText(obj, listOf("event", "side", "type", "tx_type", "action")).lowercase(Locale.US)
            val isBuy = side == "buy" || side == "swap_buy" || optBool(obj, "is_buy", false)
            val usdAmount = optNum(obj, listOf("amount_usd", "usd_amount", "volume_usd", "cost_usd", "quote_amount_usd"))
            val txPrice = optNum(obj, listOf("price", "price_usd")).takeIf { it > 0.0 } ?: latestPrice
            val wallet = optText(obj, listOf("maker", "wallet_address", "address", "trader", "from"))
            val txHash = optText(obj, listOf("tx_hash", "signature", "hash", "id"))
            val ts = normalizeTsMillis(optLongVal(obj, listOf("timestamp", "time", "ts"))).takeIf { it > 0L } ?: now
            val tags = extractTagList(obj).map { it.lowercase(Locale.US) }

            val isSmartMoney = optBool(obj, "is_smart_money", false) ||
                optBool(obj, "smart_money", false) ||
                tags.any { it.contains("smart") } ||
                path.contains("smart_money", ignoreCase = true)

            if ((isBuy || isStreamOrActivity) && isSmartMoney && usdAmount > 0.0) {
                val id = "SM_${txHash.ifBlank { "${wallet}_${ts}_${usdAmount.toInt()}" }}"
                signals.add(
                    MarketSignal(
                        id = id,
                        type = SignalType.SMART_MONEY_BUY,
                        title = "Smart Money Buy (${formatCompactUsd(usdAmount)})",
                        description = if (wallet.isNotBlank()) "Wallet ${wallet.take(6)}…${wallet.takeLast(4)} accumulated" else "Smart money wallet entry detected",
                        amountUsd = usdAmount,
                        price = txPrice,
                        walletAddress = wallet,
                        timestamp = ts
                    )
                )
            } else if (isBuy && usdAmount > 500.0) {
                val id = "LB_${txHash.ifBlank { "${wallet}_${ts}_${usdAmount.toInt()}" }}"
                signals.add(
                    MarketSignal(
                        id = id,
                        type = SignalType.LARGE_BUY,
                        title = "Large Buy > $500 (${formatCompactUsd(usdAmount)})",
                        description = if (wallet.isNotBlank()) "Whale/buyer ${wallet.take(6)}…${wallet.takeLast(4)} entered" else "Large buy order executed",
                        amountUsd = usdAmount,
                        price = txPrice,
                        walletAddress = wallet,
                        timestamp = ts
                    )
                )
            }
        }

        // Price Spike Detection: live tick jump >= +8% OR candle momentum >= +8%
        if (previousPrice > 0.0 && latestPrice > 0.0) {
            val pctJump = ((latestPrice - previousPrice) / previousPrice) * 100.0
            if (pctJump >= 8.0) {
                val bucket = now / 10_000L
                signals.add(
                    MarketSignal(
                        id = "SPIKE_TICK_$bucket",
                        type = SignalType.PRICE_SPIKE,
                        title = String.format(Locale.US, "Price Spike +%.1f%%", pctJump),
                        description = "Live price surged from ${formatSolanaPrice(previousPrice)} to ${formatSolanaPrice(latestPrice)}",
                        price = latestPrice,
                        timestamp = now
                    )
                )
            }
        } else if (latestKline.candles.size >= 2) {
            val momentum = latestKline.calculateMomentumPercent(lookbackCount = 5)
            if (momentum >= 8.0) {
                val latestTs = latestKline.latestCandle()?.timestamp ?: now
                signals.add(
                    MarketSignal(
                        id = "SPIKE_KLINE_$latestTs",
                        type = SignalType.PRICE_SPIKE,
                        title = String.format(Locale.US, "Candle Momentum +%.1f%%", momentum),
                        description = "Strong upward expansion detected across recent 5 candles",
                        price = latestKline.latestCandle()?.close ?: latestPrice,
                        timestamp = latestTs
                    )
                )
            }
        }

        return signals
    }

    private fun extractTagList(obj: JSONObject): List<String> {
        val result = mutableListOf<String>()
        val tagsArr = obj.optJSONArray("tags") ?: obj.optJSONArray("maker_token_tags")
        if (tagsArr != null) {
            for (i in 0 until tagsArr.length()) {
                val tag = tagsArr.optString(i, "").trim()
                if (tag.isNotEmpty()) result.add(tag)
            }
        }
        val singleTag = obj.optString("tag", "").trim()
        if (singleTag.isNotEmpty()) result.add(singleTag)
        return result
    }

    private fun normalizePercent(raw: Double): Double {
        if (raw <= 0.0) return 0.0
        return if (raw <= 1.0) raw * 100.0 else raw
    }

    private fun normalizeTsMillis(rawTs: Long): Long {
        if (rawTs <= 0L) return 0L
        return if (rawTs < 10_000_000_000L) rawTs * 1000L else rawTs
    }

    private fun optText(obj: JSONObject, keys: List<String>): String {
        for (k in keys) {
            if (!obj.has(k) || obj.isNull(k)) continue
            val v = obj.optString(k, "").trim()
            if (v.isNotEmpty() && !v.equals("null", ignoreCase = true)) return v
        }
        return ""
    }

    private fun optNum(obj: JSONObject, keys: List<String>): Double {
        for (k in keys) {
            if (!obj.has(k) || obj.isNull(k)) continue
            val d = obj.optDouble(k, Double.NaN)
            if (!d.isNaN() && d.isFinite() && d >= 0.0) return d
            val s = obj.optString(k, "").trim().toDoubleOrNull()
            if (s != null && s.isFinite() && s >= 0.0) return s
        }
        return 0.0
    }

    private fun optSignedNum(obj: JSONObject, keys: List<String>): Double {
        for (k in keys) {
            if (!obj.has(k) || obj.isNull(k)) continue
            val d = obj.optDouble(k, Double.NaN)
            if (!d.isNaN() && d.isFinite()) return d
            val s = obj.optString(k, "").trim().toDoubleOrNull()
            if (s != null && s.isFinite()) return s
        }
        return 0.0
    }

    private fun optWhole(obj: JSONObject, keys: List<String>): Int {
        for (k in keys) {
            if (!obj.has(k) || obj.isNull(k)) continue
            val v = obj.optInt(k, -1)
            if (v >= 0) return v
            val s = obj.optString(k, "").trim().toIntOrNull()
            if (s != null && s >= 0) return s
        }
        return 0
    }

    private fun optLongVal(obj: JSONObject, keys: List<String>): Long {
        for (k in keys) {
            if (!obj.has(k) || obj.isNull(k)) continue
            val v = obj.optLong(k, -1L)
            if (v > 0L) return v
            val d = obj.optDouble(k, Double.NaN)
            if (!d.isNaN() && d > 0.0) return d.toLong()
        }
        return 0L
    }

    private fun hasNumericValue(obj: JSONObject, keys: List<String>): Boolean = keys.any { key ->
        if (!obj.has(key) || obj.isNull(key)) false
        else {
            val raw = obj.opt(key)
            when (raw) {
                is Number -> raw.toDouble().isFinite() && raw.toDouble() >= 0.0
                is String -> raw.trim().toDoubleOrNull()?.let { it.isFinite() && it >= 0.0 } == true
                else -> false
            }
        }
    }

    private fun hasBooleanValue(obj: JSONObject, key: String): Boolean {
        if (!obj.has(key) || obj.isNull(key)) return false
        return when (val raw = obj.opt(key)) {
            is Boolean, is Number -> true
            is String -> raw.equals("true", true) || raw.equals("false", true) || raw == "1" || raw == "0"
            else -> false
        }
    }

    private fun hasNonBlankText(obj: JSONObject, key: String): Boolean =
        obj.has(key) && !obj.isNull(key) && optText(obj, listOf(key)).isNotBlank()

    private fun optBool(obj: JSONObject, key: String, defaultValue: Boolean): Boolean {
        if (!obj.has(key) || obj.isNull(key)) return defaultValue
        val raw = obj.opt(key)
        return when (raw) {
            is Boolean -> raw
            is Number -> raw.toInt() == 1
            is String -> raw.equals("true", ignoreCase = true) || raw == "1"
            else -> defaultValue
        }
    }

    private fun formatCompactUsd(amount: Double): String {
        val absVal = abs(amount)
        return when {
            absVal >= 1_000_000.0 -> String.format(Locale.US, "$%.2fM", absVal / 1_000_000.0)
            absVal >= 1_000.0 -> String.format(Locale.US, "$%.1fK", absVal / 1_000.0)
            else -> String.format(Locale.US, "$%.0f", absVal)
        }
    }
}
