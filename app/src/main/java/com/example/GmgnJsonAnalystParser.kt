package com.example

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs

/**
 * Defensive parser mapping GMGN `/api/v1/token_info/sol/{mint}` JSON payloads
 * into [TokenAnalysisResult] (TokenInfo, TokenPool, TokenSecurity, 1m price change, and MarketSignals).
 */
object GmgnJsonAnalystParser {

    val TOP10_HOLDER_KEYS = listOf(
        "top_10_holder_rate",
        "top10_holder_rate",
        "top_10_holders_rate",
        "top10_holders_rate",
        "top10_holder_percent",
        "top_10_holder_percent",
        "top_10_holders_percent",
        "top10_holders_percent",
        "top_10_rate",
        "top10_rate",
        "top_10_holder_pct",
        "top10_holder_pct",
        "top_10_hold_rate",
        "top10_hold_rate",
        "top_10_percent",
        "top10_percent",
        "holder_top10_rate",
        "holder_top_10_rate"
    )

    /**
     * Detects HTTP 200 payloads from GMGN that contain no usable token data
     * (blank body, HTML challenge, non-zero GMGN error code without data, or `data: null` / `{}`).
     */
    fun isEmptyOrNullGmgnPayload(rawJson: String?): Boolean {
        val trimmed = rawJson?.trim().orEmpty()
        if (trimmed.isEmpty()) return true
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) return true
        return try {
            if (trimmed.startsWith("{")) {
                isEmptyOrNullParsedRoot(JSONObject(trimmed), null)
            } else {
                isEmptyOrNullParsedRoot(null, JSONArray(trimmed))
            }
        } catch (_: org.json.JSONException) {
            true
        } catch (_: RuntimeException) {
            val compact = trimmed.replace("\\s+".toRegex(), "").lowercase(Locale.US)
            compact == "{}" ||
                compact == "[]" ||
                compact.contains("\"data\":null") ||
                compact.contains("\"data\":\"\"") ||
                compact.contains("\"data\":{}") ||
                compact.contains("\"data\":[]") ||
                (compact.contains("\"code\":") && !compact.contains("\"code\":0"))
        }
    }

    private fun isEmptyOrNullParsedRoot(rootObj: JSONObject?, rootArr: JSONArray?): Boolean {
        if (rootObj != null) {
            val code = if (rootObj.has("code") && !rootObj.isNull("code")) rootObj.optInt("code", 0) else 0
            if (code != 0) return true
            if (rootObj.has("data")) {
                if (rootObj.isNull("data")) return true
                val dataRaw = rootObj.opt("data")
                if (dataRaw is String && (dataRaw.isBlank() || dataRaw.equals("null", ignoreCase = true))) return true
                val dataObj = rootObj.optJSONObject("data")
                if (dataObj != null && dataObj.length() == 0) return true
                val dataArr = rootObj.optJSONArray("data")
                if (dataArr != null && dataArr.length() == 0) return true
            }
            return rootObj.length() == 0
        }
        return rootArr == null || rootArr.length() == 0
    }

    fun parseAndMerge(
        current: TokenAnalysisResult,
        url: String,
        rawJson: String,
        previousPrice: Double
    ): TokenAnalysisResult = parseIfNonEmpty(current, url, rawJson, previousPrice).second

    /**
     * Splits a multi-token GMGN batch payload (e.g. `POST /api/v1/mutil_window_token_info`) into
     * isolated per-mint single-token JSON strings (`{"code":0,"msg":"success","data":...}`) so
     * sibling token nodes (`pool`, `security`, `signals`) never leak across mints during parsing.
     */
    fun extractBatchTokenPayloads(
        rawJson: String,
        targetMints: List<String>
    ): Map<String, String> {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty() || (!trimmed.startsWith("{") && !trimmed.startsWith("["))) {
            return emptyMap()
        }
        val cleanTargets = targetMints.mapNotNull { m ->
            m.trim().takeIf { it.isNotEmpty() }
        }
        if (cleanTargets.isEmpty()) return emptyMap()
        val canonicalByLower = cleanTargets.associateBy { it.lowercase(Locale.US) }

        return try {
            val rootObj = if (trimmed.startsWith("{")) JSONObject(trimmed) else null
            val rootArr = if (trimmed.startsWith("[")) JSONArray(trimmed) else null
            if (isEmptyOrNullParsedRoot(rootObj, rootArr)) return emptyMap()

            val out = linkedMapOf<String, String>()

            fun recordCandidate(obj: JSONObject, explicitKeyMint: String? = null) {
                val candidateMints = sequenceOf(
                    explicitKeyMint,
                    optText(obj, listOf("token_address", "base_address", "token_mint", "mint", "address"))
                ).mapNotNull { raw ->
                    raw?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
                }
                val matchedMint = candidateMints
                    .mapNotNull { canonicalByLower[it.lowercase(Locale.US)] }
                    .firstOrNull()
                    ?: return
                val lowerKey = matchedMint.lowercase(Locale.US)
                if (out.containsKey(lowerKey)) return

                val wrappedData = JSONObject(obj.toString())
                if (!wrappedData.has("address") || wrappedData.optString("address").isBlank()) {
                    wrappedData.put("address", matchedMint)
                }
                val singleDoc = JSONObject().apply {
                    put("code", 0)
                    put("msg", "success")
                    put("data", wrappedData)
                }.toString()
                out[lowerKey] = singleDoc
            }

            fun inspectArray(arr: JSONArray) {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    recordCandidate(item)
                }
            }

            if (rootArr != null) {
                inspectArray(rootArr)
            } else if (rootObj != null) {
                val dataArr = rootObj.optJSONArray("data")
                val dataObj = rootObj.optJSONObject("data")
                when {
                    dataArr != null -> inspectArray(dataArr)
                    dataObj != null -> {
                        val nestedArr = listOf("list", "tokens", "rows", "items")
                            .firstNotNullOfOrNull { dataObj.optJSONArray(it) }
                        if (nestedArr != null) {
                            inspectArray(nestedArr)
                        } else {
                            // Either a single token object OR a map keyed by mint address
                            recordCandidate(dataObj)
                            val keys = dataObj.keys()
                            while (keys.hasNext()) {
                                val k = keys.next()
                                val child = dataObj.optJSONObject(k) ?: continue
                                recordCandidate(child, explicitKeyMint = k)
                            }
                        }
                    }
                    else -> recordCandidate(rootObj)
                }
            }
            out
        } catch (_: Exception) {
            emptyMap()
        }
    }

    /**
     * Single-pass parser returning `(isEmptyOrErrorPayload, mergedResult)` so callers avoid
     * decoding the GMGN JSON payload multiple times on the hot path.
     */
    fun parseIfNonEmpty(
        current: TokenAnalysisResult,
        url: String,
        rawJson: String,
        previousPrice: Double
    ): Pair<Boolean, TokenAnalysisResult> {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty() || (!trimmed.startsWith("{") && !trimmed.startsWith("["))) {
            return true to current
        }

        val rootObj: JSONObject?
        val rootArr: JSONArray?
        try {
            if (trimmed.startsWith("{")) {
                rootObj = JSONObject(trimmed)
                rootArr = null
            } else {
                rootObj = null
                rootArr = JSONArray(trimmed)
            }
        } catch (_: Exception) {
            return true to current
        }

        if (rootObj != null && rootObj.optBoolean("wsBinaryDiagnostic", false)) {
            return false to current
        }
        if (isEmptyOrNullParsedRoot(rootObj, rootArr)) {
            return true to current
        }

        val lowerUrl = url.lowercase(Locale.US)
        var nextInfo = current.info
        var nextPool = current.pool
        var nextSecurity = current.security
        val nextSignals = current.signals.toMutableList()

        val allObjects = collectAllObjects(rootObj, rootArr)
        val targetMint = current.contractAddress.trim()

        // 1. TokenInfo extraction (merge ascending by score so richer objects win while keeping sibling fields)
        val infoObjects = selectTokenInfoObjects(allObjects, lowerUrl, targetMint)
        for (infoObj in infoObjects) {
            nextInfo = mergeTokenInfo(nextInfo, infoObj)
        }

        // 2. TokenPool extraction
        val poolObjects = selectPoolObjects(allObjects, lowerUrl, targetMint)
        for (poolObj in poolObjects) {
            nextPool = mergeTokenPool(nextPool, poolObj, nextInfo.liquidity)
        }
        if (nextPool.liquidityDepthUsd <= 0.0 && nextInfo.liquidity > 0.0) {
            nextPool = nextPool.copy(liquidityDepthUsd = nextInfo.liquidity)
        }

        // 3. TokenSecurity extraction (merge across data, data.security, data.dev, data.holder_stat, etc.)
        val securityObjects = selectSecurityObjects(allObjects, lowerUrl, targetMint)
        for (securityObj in securityObjects) {
            nextSecurity = mergeTokenSecurity(nextSecurity, securityObj, excludePoolAddress = nextPool.poolAddress)
        }

        // 4. MarketSignal extraction (SMART_MONEY_BUY, LARGE_BUY > $500, PRICE_SPIKE via tick or 1m change)
        val incomingSignals = extractSignals(
            allObjects = allObjects,
            lowerUrl = lowerUrl,
            previousPrice = previousPrice,
            latestPrice = nextInfo.price,
            priceChange1mPct = nextInfo.priceChange1mPct
        )
        if (incomingSignals.isNotEmpty()) {
            val existingIds = nextSignals.mapTo(HashSet()) { it.id }
            for (sig in incomingSignals) {
                if (existingIds.add(sig.id)) {
                    nextSignals.add(0, sig)
                }
            }
        }

        return false to current.copy(
            info = nextInfo,
            pool = nextPool,
            security = nextSecurity,
            signals = nextSignals.take(100),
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

    fun summarizeEndpoint(url: String): String {
        val lower = url.lowercase(Locale.US)
        return when {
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
        if (depth > 5 || out.size > 160) return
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
        if (depth > 5 || out.size > 160) return
        val limit = arr.length().coerceAtMost(20)
        for (i in 0 until limit) {
            when (val item = arr.opt(i)) {
                is JSONObject -> walkObj(item, path, depth + 1, out)
                is JSONArray -> walkArr(item, path, depth + 1, out)
            }
        }
    }

    private fun matchesTargetMint(obj: JSONObject, targetMint: String, includeGenericAddress: Boolean): Boolean {
        if (targetMint.isBlank()) return true
        val keys = if (includeGenericAddress) {
            listOf("token_address", "base_address", "token_mint", "mint", "address")
        } else {
            listOf("token_address", "base_address", "token_mint", "mint")
        }
        val found = keys.mapNotNull { k ->
            if (!obj.has(k) || obj.isNull(k)) null
            else obj.optString(k, "").trim().takeIf { it.length >= 25 && !it.equals("null", true) }
        }
        if (found.isEmpty()) return true
        return found.any { it == targetMint }
    }

    private fun selectTokenInfoObjects(
        objects: List<Pair<String, JSONObject>>,
        lowerUrl: String,
        targetMint: String
    ): List<JSONObject> {
        return objects
            .filter { (path, obj) ->
                val p = path.lowercase(Locale.US)
                val isPoolOrSecSubnode = p.endsWith("pool") || p.endsWith("pool_info") ||
                    p.endsWith("security") || p.endsWith("dev")
                val hasTokenMetrics = obj.has("price") || obj.has("liquidity") ||
                    obj.has("total_supply") || obj.has("totalSupply") ||
                    obj.has("holder_count") || obj.has("holders") ||
                    obj.has("volume_24h") || obj.has("volume_1h") ||
                    obj.has("market_cap") || obj.has("fdv") ||
                    obj.has("price_change_percent1m") || obj.has("price_change_1m") ||
                    obj.has("price_1m")
                hasTokenMetrics &&
                    matchesTargetMint(obj, targetMint, includeGenericAddress = !isPoolOrSecSubnode) && (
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
            .sortedBy { (path, obj) ->
                var score = 0
                if (obj.has("price")) score += 2
                if (obj.has("price_change_percent1m") || obj.has("price_change_1m") || obj.has("price_1m")) score += 2
                if (obj.has("liquidity")) score += 2
                if (obj.has("total_supply") || obj.has("totalSupply")) score += 2
                if (obj.has("market_cap") || obj.has("fdv")) score += 1
                if (obj.has("volume_24h") || obj.has("volume_1h") || obj.has("volume")) score += 1
                if (obj.has("holder_count") || obj.has("holders")) score += 1
                if (obj.has("creator") || obj.has("dev_address") || obj.has("creator_address")) score += 1
                if (path.equals("data", ignoreCase = true) || path.endsWith("token_info")) score += 2
                score
            }
            .map { it.second }
    }

    private fun mergeTokenInfo(current: TokenInfo, obj: JSONObject): TokenInfo {
        val symbol = optText(obj, listOf("symbol", "base_symbol", "token_symbol"))
            .ifBlank { current.symbol }
        val name = optText(obj, listOf("name", "base_name", "token_name"))
            .ifBlank { current.name }
        val nestedPriceObj = obj.optJSONObject("price")
        val directPrice = optNum(obj, listOf("price", "price_usd", "usd_price"))
            .takeIf { it > 0.0 }
            ?: nestedPriceObj?.let { optNum(it, listOf("price", "price_usd", "usd_price")) }?.takeIf { it > 0.0 }
            ?: current.price
        val liquidity = optNum(obj, listOf("liquidity", "liq", "liquidity_usd", "pool_liquidity"))
            .takeIf { it > 0.0 }
            ?: current.liquidity
        val directSupply = optNum(obj, listOf("total_supply", "totalSupply", "supply", "circulating_supply", "max_supply"))
            .takeIf { it > 0.0 }
        val marketCapFallback = optNum(obj, listOf("market_cap", "fdv", "mc"))
            .takeIf { it > 0.0 }
            ?: nestedPriceObj?.let { optNum(it, listOf("market_cap", "fdv")) }?.takeIf { it > 0.0 }
        val totalSupply = directSupply
            ?: current.totalSupply.takeIf { it > 0.0 }
            ?: if (marketCapFallback != null && directPrice > 0.0) marketCapFallback / directPrice else 0.0
        val volume24h = optNum(obj, listOf("volume_24h", "vol_24h", "volume", "volume_1h", "volume_5m", "volume_1m"))
            .takeIf { it > 0.0 }
            ?: nestedPriceObj?.let { optNum(it, listOf("volume_24h", "volume_1h", "volume_5m", "volume_1m", "volume")) }?.takeIf { it > 0.0 }
            ?: current.volume24h

        val m1Buys = optWhole(obj, listOf("buys_1m", "m1_buys"))
            .takeIf { it > 0 }
            ?: nestedPriceObj?.let { optWhole(it, listOf("buys_1m", "m1_buys")) }?.takeIf { it > 0 }
            ?: 0
        val m1Sells = optWhole(obj, listOf("sells_1m", "m1_sells"))
            .takeIf { it > 0 }
            ?: nestedPriceObj?.let { optWhole(it, listOf("sells_1m", "m1_sells")) }?.takeIf { it > 0 }
            ?: 0
        val m5Buys = optWhole(obj, listOf("buys_5m", "m5_buys"))
            .takeIf { it > 0 }
            ?: nestedPriceObj?.let { optWhole(it, listOf("buys_5m", "m5_buys")) }?.takeIf { it > 0 }
            ?: 0
        val m5Sells = optWhole(obj, listOf("sells_5m", "m5_sells"))
            .takeIf { it > 0 }
            ?: nestedPriceObj?.let { optWhole(it, listOf("sells_5m", "m5_sells")) }?.takeIf { it > 0 }
            ?: 0
        val fallbackBuys = optWhole(obj, listOf("buys", "buys_24h", "buy_count", "buys_1h"))
            .takeIf { it > 0 }
            ?: nestedPriceObj?.let { optWhole(it, listOf("buys_24h", "buys_1h", "buys")) }?.takeIf { it > 0 }
            ?: current.buysCount
        val fallbackSells = optWhole(obj, listOf("sells", "sells_24h", "sell_count", "sells_1h"))
            .takeIf { it > 0 }
            ?: nestedPriceObj?.let { optWhole(it, listOf("sells_24h", "sells_1h", "sells")) }?.takeIf { it > 0 }
            ?: current.sellsCount

        val buys = when {
            m1Buys + m1Sells >= 3 -> m1Buys
            m5Buys + m5Sells >= 5 -> m5Buys
            else -> fallbackBuys
        }
        val sells = when {
            m1Buys + m1Sells >= 3 -> m1Sells
            m5Buys + m5Sells >= 5 -> m5Sells
            else -> fallbackSells
        }

        val holders = optWhole(obj, listOf("holder_count", "holders", "total_holders"))
            .takeIf { it > 0 } ?: current.holderCount

        val nestedDevObj = obj.optJSONObject("dev")
        val devAddress = optText(obj, listOf("dev_address", "creator_address", "creator", "deployer"))
            .ifBlank { nestedDevObj?.let { optText(it, listOf("creator_address", "dev_address", "creator")) }.orEmpty() }
            .ifBlank { current.devAddress }

        val devPctKeys = listOf(
            "dev_holding_percent",
            "creator_token_balance_ratio",
            "dev_hold_ratio",
            "creator_balance_rate",
            "dev_team_hold_rate",
            "dev_percent"
        )
        val hasDirectDevPct = devPctKeys.any { obj.has(it) && !obj.isNull(it) } ||
            (nestedDevObj != null && devPctKeys.any { nestedDevObj.has(it) && !nestedDevObj.isNull(it) })
        val rawDevPct = optNum(obj, devPctKeys).let { direct ->
            if (direct > 0.0 || nestedDevObj == null) direct
            else optNum(nestedDevObj, devPctKeys)
        }
        val creatorClosed = optText(obj, listOf("creator_token_status")).contains("close", ignoreCase = true) ||
            (nestedDevObj?.let { optText(it, listOf("creator_token_status")).contains("close", ignoreCase = true) } == true) ||
            (obj.has("creator_token_balance") && !obj.isNull("creator_token_balance") &&
                optNum(obj, listOf("creator_token_balance")) == 0.0) ||
            (nestedDevObj != null && nestedDevObj.has("creator_token_balance") &&
                !nestedDevObj.isNull("creator_token_balance") &&
                optNum(nestedDevObj, listOf("creator_token_balance")) == 0.0)
        val devHoldingPct = when {
            hasDirectDevPct && rawDevPct >= 0.0 -> normalizePercent(rawDevPct)
            creatorClosed -> 0.0
            else -> current.devHoldingPercent
        }

        val change1mKeys = listOf(
            "price_change_percent1m",
            "price_change_percent_1m",
            "price_change_1m",
            "priceChange1m",
            "m1_price_change",
            "change_1m",
            "chg_1m"
        )
        val nestedChangeMap = obj.optJSONObject("price_change_percent")
            ?: nestedPriceObj?.optJSONObject("price_change_percent")
        val explicitChange1m = optSignedNum(obj, change1mKeys)
            ?: nestedPriceObj?.let { optSignedNum(it, change1mKeys) }
            ?: nestedChangeMap?.let { optSignedNum(it, listOf("1m", "m1")) }
        val price1mRef = optNum(obj, listOf("price_1m"))
            .takeIf { it > 0.0 }
            ?: nestedPriceObj?.let { optNum(it, listOf("price_1m")) }?.takeIf { it > 0.0 }
        val derivedChange1m = if (explicitChange1m != null) {
            explicitChange1m
        } else if (directPrice > 0.0 && price1mRef != null && price1mRef > 0.0) {
            ((directPrice - price1mRef) / price1mRef) * 100.0
        } else {
            current.priceChange1mPct
        }

        return current.copy(
            symbol = symbol,
            name = name,
            price = directPrice,
            liquidity = liquidity,
            totalSupply = totalSupply,
            volume24h = volume24h,
            buysCount = buys,
            sellsCount = sells,
            holderCount = holders,
            devAddress = devAddress,
            devHoldingPercent = devHoldingPct,
            priceChange1mPct = derivedChange1m?.takeIf { it.isFinite() }
        )
    }

    private fun selectPoolObjects(
        objects: List<Pair<String, JSONObject>>,
        lowerUrl: String,
        targetMint: String
    ): List<JSONObject> {
        return objects
            .filter { (path, obj) ->
                val p = path.lowercase(Locale.US)
                val isPoolCandidate = obj.has("pool_address") || obj.has("pair_address") ||
                    obj.has("base_reserve") || obj.has("quote_reserve") ||
                    ((p.contains("pool") || p.contains("pair") || lowerUrl.contains("pool")) &&
                        (obj.has("dex") || obj.has("dex_name") || obj.has("dex_type") ||
                            obj.has("exchange") || obj.has("exchange_name") || obj.has("pool_type") ||
                            obj.has("protocol") || obj.has("amm") || obj.has("liquidity") || obj.has("address")))
                isPoolCandidate && matchesTargetMint(obj, targetMint, includeGenericAddress = false)
            }
            .sortedBy { (path, obj) ->
                val p = path.lowercase(Locale.US)
                var score = 0
                if (obj.has("pool_address") || obj.has("pair_address")) score += 2
                if (obj.has("base_reserve") || obj.has("quote_reserve")) score += 1
                if (obj.has("dex") || obj.has("dex_name") || obj.has("dex_type") ||
                    obj.has("exchange") || obj.has("exchange_name") || obj.has("pool_type") ||
                    obj.has("protocol") || obj.has("amm")) score += 4
                if (p.contains("pool") || p.contains("pair")) score += 3
                score
            }
            .map { it.second }
    }

    private fun mergeTokenPool(current: TokenPool, obj: JSONObject, fallbackLiquidity: Double): TokenPool {
        val poolAddr = optText(obj, listOf("pool_address", "pair_address", "pool", "address"))
            .ifBlank { current.poolAddress }
        val explicitDex = optText(
            obj,
            listOf("dex_name", "dex", "dex_type", "exchange", "exchange_name", "pool_type", "pool_dex", "protocol", "amm", "market_name")
        )
        val launchpad = optText(obj, listOf("launchpad", "launchpad_name"))
        val rawDex = explicitDex.ifBlank {
            if (current.dexName.isBlank()) launchpad else ""
        }
        val dexName = when {
            rawDex.contains("pumpswap", ignoreCase = true) ||
                rawDex.contains("pump_swap", ignoreCase = true) ||
                rawDex.contains("pump_amm", ignoreCase = true) ||
                rawDex.contains("pump-amm", ignoreCase = true) -> "PumpSwap"
            rawDex.contains("raydium", ignoreCase = true) -> "Raydium"
            rawDex.contains("meteora", ignoreCase = true) ||
                rawDex.contains("dlmm", ignoreCase = true) ||
                rawDex.contains("damm", ignoreCase = true) ||
                rawDex.equals("dbc", ignoreCase = true) ||
                rawDex.contains("_dbc", ignoreCase = true) ||
                rawDex.contains("-dbc", ignoreCase = true) ||
                rawDex.contains("dynamic_bonding_curve", ignoreCase = true) -> "Meteora"
            rawDex.contains("orca", ignoreCase = true) ||
                rawDex.contains("whirlpool", ignoreCase = true) -> "Orca"
            rawDex.contains("pump", ignoreCase = true) -> "Pump.fun"
            rawDex.isNotBlank() -> rawDex
            else -> current.dexName
        }
        val baseReserve = optNum(obj, listOf("base_reserve", "token_reserve", "base_amount"))
            .takeIf { it > 0.0 } ?: current.baseReserve
        val quoteReserve = optNum(obj, listOf("quote_reserve", "sol_reserve", "quote_amount"))
            .takeIf { it > 0.0 } ?: current.quoteReserve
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

    private fun selectSecurityObjects(
        objects: List<Pair<String, JSONObject>>,
        lowerUrl: String,
        targetMint: String
    ): List<JSONObject> {
        return objects
            .filter { (path, obj) ->
                val p = path.lowercase(Locale.US)
                val isSecSubnode = p.contains("security") || p.contains("rug") || p.endsWith("dev") ||
                    p.contains("holder") || p.contains("pool") || p.contains("stat") || p.contains("token")
                val isSecCandidate = isSecSubnode || lowerUrl.contains("security") ||
                    obj.has("rug_ratio") || obj.has("rug_score") || obj.has("rug_rate") ||
                    TOP10_HOLDER_KEYS.any { obj.has(it) } ||
                    obj.has("renounced_mint") || obj.has("renounced_freeze_account") ||
                    obj.has("mint_renounced") || obj.has("freeze_renounced") ||
                    obj.has("is_mint_renounced") || obj.has("is_freeze_renounced") ||
                    obj.has("renounced_freeze") || obj.has("mint_authority_renounced") ||
                    obj.has("freeze_authority_renounced") || obj.has("disable_mint") ||
                    obj.has("disable_freeze") || obj.has("mint_authority_disabled") ||
                    obj.has("freeze_authority_disabled") || obj.has("mint_disabled") ||
                    obj.has("freeze_disabled") || obj.has("renounced") || obj.has("is_renounced") ||
                    obj.has("is_mintable") || obj.has("mintable") || obj.has("can_mint") || obj.has("mint_authority") ||
                    obj.has("is_freezable") || obj.has("freezable") || obj.has("can_freeze") || obj.has("freeze_authority") ||
                    obj.has("is_lp_burned") || obj.has("lp_burn") || obj.has("lp_burn_ratio") ||
                    obj.has("burn_ratio") || obj.has("burn_status") ||
                    obj.has("is_honeypot") || obj.has("honeypot_related") || obj.has("is_show_alert") ||
                    obj.has("is_blacklisted") || obj.has("is_blacklist") ||
                    obj.has("dev_risk_status") || obj.has("dev_action") ||
                    obj.has("creator_status") || obj.has("rug_status") ||
                    obj.has("holders") || obj.has("top_holders")
                isSecCandidate && matchesTargetMint(obj, targetMint, includeGenericAddress = !isSecSubnode)
            }
            .sortedBy { (path, obj) ->
                var score = 0
                if (obj.has("rug_ratio") || obj.has("rug_score")) score += 2
                if (TOP10_HOLDER_KEYS.any { obj.has(it) && !obj.isNull(it) }) score += 2
                if (obj.has("is_mintable") || obj.has("renounced_mint")) score += 2
                if (obj.has("is_lp_burned") || obj.has("burn_ratio") || obj.has("burn_status")) score += 2
                if (path.contains("security", ignoreCase = true)) score += 2
                score
            }
            .map { it.second }
    }

    private fun mergeTokenSecurity(
        current: TokenSecurity,
        obj: JSONObject,
        excludePoolAddress: String = ""
    ): TokenSecurity {
        val hasRugKey = obj.has("rug_ratio") || obj.has("rug_score") || obj.has("rug_rate")
        val rawRug = optNum(obj, listOf("rug_ratio", "rug_score", "rug_rate"))
        val rugRatio = if (rawRug >= 0.0 && hasRugKey) {
            normalizePercent(rawRug)
        } else {
            current.rugRatio
        }

        val explicitTop10Raw = optNumNullable(obj, TOP10_HOLDER_KEYS)
        val arrayTop10Pct = if (explicitTop10Raw == null) extractTop10FromHoldersArray(obj, excludePoolAddress) else null
        val top10DataAvailable = explicitTop10Raw != null || arrayTop10Pct != null || current.top10DataAvailable
        val top10Pct = when {
            explicitTop10Raw != null -> normalizePercent(explicitTop10Raw)
            arrayTop10Pct != null -> arrayTop10Pct
            else -> current.top10HolderPercent
        }

        val (mintableParsed, mintCheckedHere) = when {
            obj.has("is_mintable") && !obj.isNull("is_mintable") -> optBool(obj, "is_mintable", current.isMintable) to true
            obj.has("mintable") && !obj.isNull("mintable") -> optBool(obj, "mintable", current.isMintable) to true
            obj.has("can_mint") && !obj.isNull("can_mint") -> optBool(obj, "can_mint", current.isMintable) to true
            obj.has("mint_authority") -> {
                if (obj.isNull("mint_authority")) {
                    false to true
                } else {
                    val authorityText = optText(obj, listOf("mint_authority"))
                    val mintable = when {
                        authorityText.isBlank() ||
                            authorityText.equals("false", ignoreCase = true) ||
                            authorityText == "0" ||
                            authorityText.equals("none", ignoreCase = true) ||
                            authorityText.equals("renounced", ignoreCase = true) ||
                            authorityText.equals("disabled", ignoreCase = true) -> false
                        else -> true
                    }
                    mintable to true
                }
            }
            obj.has("renounced_mint") && !obj.isNull("renounced_mint") -> (!optBool(obj, "renounced_mint", true)) to true
            obj.has("mint_renounced") && !obj.isNull("mint_renounced") -> (!optBool(obj, "mint_renounced", true)) to true
            obj.has("is_mint_renounced") && !obj.isNull("is_mint_renounced") -> (!optBool(obj, "is_mint_renounced", true)) to true
            obj.has("mint_authority_renounced") && !obj.isNull("mint_authority_renounced") -> (!optBool(obj, "mint_authority_renounced", true)) to true
            obj.has("disable_mint") && !obj.isNull("disable_mint") -> (!optBool(obj, "disable_mint", true)) to true
            obj.has("mint_authority_disabled") && !obj.isNull("mint_authority_disabled") -> (!optBool(obj, "mint_authority_disabled", true)) to true
            obj.has("mint_disabled") && !obj.isNull("mint_disabled") -> (!optBool(obj, "mint_disabled", true)) to true
            obj.has("is_renounced") && !obj.isNull("is_renounced") -> (!optBool(obj, "is_renounced", true)) to true
            obj.has("renounced") && !obj.isNull("renounced") -> (!optBool(obj, "renounced", true)) to true
            else -> current.isMintable to false
        }
        val isMintable = mintableParsed
        val mintAuthorityChecked = current.mintAuthorityChecked || mintCheckedHere

        val (freezableParsed, freezeCheckedHere) = when {
            obj.has("is_freezable") && !obj.isNull("is_freezable") -> optBool(obj, "is_freezable", current.isFreezable) to true
            obj.has("freezable") && !obj.isNull("freezable") -> optBool(obj, "freezable", current.isFreezable) to true
            obj.has("can_freeze") && !obj.isNull("can_freeze") -> optBool(obj, "can_freeze", current.isFreezable) to true
            obj.has("freeze_authority") -> {
                if (obj.isNull("freeze_authority")) {
                    false to true
                } else {
                    val authorityText = optText(obj, listOf("freeze_authority"))
                    val freezable = when {
                        authorityText.isBlank() ||
                            authorityText.equals("false", ignoreCase = true) ||
                            authorityText == "0" ||
                            authorityText.equals("none", ignoreCase = true) ||
                            authorityText.equals("renounced", ignoreCase = true) ||
                            authorityText.equals("disabled", ignoreCase = true) -> false
                        else -> true
                    }
                    freezable to true
                }
            }
            obj.has("renounced_freeze_account") && !obj.isNull("renounced_freeze_account") ->
                (!optBool(obj, "renounced_freeze_account", true)) to true
            obj.has("renounced_freeze") && !obj.isNull("renounced_freeze") ->
                (!optBool(obj, "renounced_freeze", true)) to true
            obj.has("freeze_renounced") && !obj.isNull("freeze_renounced") ->
                (!optBool(obj, "freeze_renounced", true)) to true
            obj.has("is_freeze_renounced") && !obj.isNull("is_freeze_renounced") ->
                (!optBool(obj, "is_freeze_renounced", true)) to true
            obj.has("freeze_authority_renounced") && !obj.isNull("freeze_authority_renounced") ->
                (!optBool(obj, "freeze_authority_renounced", true)) to true
            obj.has("disable_freeze") && !obj.isNull("disable_freeze") ->
                (!optBool(obj, "disable_freeze", true)) to true
            obj.has("freeze_authority_disabled") && !obj.isNull("freeze_authority_disabled") ->
                (!optBool(obj, "freeze_authority_disabled", true)) to true
            obj.has("freeze_disabled") && !obj.isNull("freeze_disabled") ->
                (!optBool(obj, "freeze_disabled", true)) to true
            obj.has("is_renounced") && !obj.isNull("is_renounced") ->
                (!optBool(obj, "is_renounced", true)) to true
            obj.has("renounced") && !obj.isNull("renounced") ->
                (!optBool(obj, "renounced", true)) to true
            else -> current.isFreezable to false
        }
        val isFreezable = freezableParsed
        val freezeAuthorityChecked = current.freezeAuthorityChecked || freezeCheckedHere

        val burnRatio = optNum(obj, listOf("burn_ratio", "lp_burn_ratio"))
        val burnText = optText(obj, listOf("burn_status"))
        val isLpBurned = when {
            obj.has("is_lp_burned") && !obj.isNull("is_lp_burned") -> optBool(obj, "is_lp_burned", current.isLpBurned)
            obj.has("lp_burn") && !obj.isNull("lp_burn") -> optBool(obj, "lp_burn", current.isLpBurned)
            burnText.isNotBlank() ->
                burnText.contains("burn", ignoreCase = true) &&
                    !burnText.contains("not", ignoreCase = true) &&
                    !burnText.contains("unburn", ignoreCase = true) &&
                    !burnText.equals("false", ignoreCase = true) &&
                    !burnText.equals("none", ignoreCase = true)
            burnRatio > 0.0 -> burnRatio >= 0.9 || burnRatio >= 90.0
            else -> current.isLpBurned
        }

        val isHoneypot = (obj.has("is_honeypot") && !obj.isNull("is_honeypot") && optBool(obj, "is_honeypot", false)) ||
            (obj.has("honeypot_related") && !obj.isNull("honeypot_related") && optBool(obj, "honeypot_related", false)) ||
            (obj.has("is_blacklisted") && !obj.isNull("is_blacklisted") && optBool(obj, "is_blacklisted", false)) ||
            (obj.has("is_blacklist") && !obj.isNull("is_blacklist") && optBool(obj, "is_blacklist", false))
        val isShowAlert = obj.has("is_show_alert") && !obj.isNull("is_show_alert") && optBool(obj, "is_show_alert", false)
        val hasAnySecSignal = hasRugKey || top10DataAvailable || mintAuthorityChecked || freezeAuthorityChecked ||
            obj.has("is_lp_burned") || obj.has("lp_burn") || obj.has("burn_ratio") || obj.has("burn_status") ||
            obj.has("is_honeypot") || obj.has("honeypot_related") || obj.has("is_show_alert") ||
            obj.has("is_blacklisted") || obj.has("is_blacklist")

        val rawRiskStatus = optText(obj, listOf("dev_risk_status", "rug_status"))
            .ifBlank {
                optText(obj, listOf("dev_action", "creator_status")).takeIf { txt ->
                    txt.contains("SAFE", true) || txt.contains("WARN", true) ||
                        txt.contains("DANGER", true) || txt.contains("HIGH", true) ||
                        txt.contains("MEDIUM", true) || txt.contains("LOW", true) ||
                        txt.contains("RUG", true)
                }.orEmpty()
            }
        val devRiskStatus = when {
            rawRiskStatus.isNotBlank() -> rawRiskStatus
            isMintable || isFreezable || isHoneypot || rugRatio >= 50.0 -> "DANGER"
            isShowAlert || rugRatio >= 20.0 || top10Pct >= 35.0 -> "WARN"
            current.devRiskStatus != "UNKNOWN" -> current.devRiskStatus
            hasAnySecSignal -> "SAFE"
            else -> "UNKNOWN"
        }

        return current.copy(
            rugRatio = rugRatio,
            top10HolderPercent = top10Pct,
            devRiskStatus = devRiskStatus,
            isMintable = isMintable,
            isFreezable = isFreezable,
            isLpBurned = isLpBurned,
            top10DataAvailable = top10DataAvailable,
            mintAuthorityChecked = mintAuthorityChecked,
            freezeAuthorityChecked = freezeAuthorityChecked
        )
    }

    private fun extractTop10FromHoldersArray(obj: JSONObject, excludePoolAddress: String): Double? {
        val arr = obj.optJSONArray("holders") ?: obj.optJSONArray("top_holders") ?: return null
        if (arr.length() == 0) return null
        var sum = 0.0
        var counted = 0
        for (i in 0 until arr.length()) {
            if (counted >= 10) break
            val item = arr.optJSONObject(i) ?: continue
            val addr = optText(item, listOf("address", "holder_address", "wallet_address"))
            if (excludePoolAddress.isNotBlank() && addr.equals(excludePoolAddress, ignoreCase = true)) continue
            val isPoolTag = optBool(item, "is_pool", false) || optBool(item, "is_liquidity_pool", false)
            if (isPoolTag) continue
            val rawPct = optNumNullable(
                item,
                listOf("holding_percent", "percent", "pct", "rate", "amount_percentage", "share", "ratio")
            ) ?: continue
            sum += normalizePercent(rawPct)
            counted++
        }
        return if (counted > 0) sum.coerceIn(0.0, 100.0) else null
    }

    private fun extractSignals(
        allObjects: List<Pair<String, JSONObject>>,
        lowerUrl: String,
        previousPrice: Double,
        latestPrice: Double,
        priceChange1mPct: Double?
    ): List<MarketSignal> {
        val signals = mutableListOf<MarketSignal>()
        val now = System.currentTimeMillis()

        val isStreamOrActivity = lowerUrl.contains("trade") || lowerUrl.contains("activity") ||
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

        // Price Spike Detection: live tick jump >= +8% OR 1m change >= +8%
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
        } else if (priceChange1mPct != null && priceChange1mPct.isFinite() && priceChange1mPct >= 8.0) {
            val bucket = now / 10_000L
            signals.add(
                MarketSignal(
                    id = "SPIKE_1M_$bucket",
                    type = SignalType.PRICE_SPIKE,
                    title = String.format(Locale.US, "1m Change +%.1f%%", priceChange1mPct),
                    description = String.format(Locale.US, "Strong 1m upward expansion (+%.1f%%)", priceChange1mPct),
                    price = latestPrice,
                    timestamp = now
                )
            )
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

    private fun optNum(obj: JSONObject, keys: List<String>): Double =
        optNumNullable(obj, keys) ?: 0.0

    private fun optNumNullable(obj: JSONObject, keys: List<String>): Double? {
        for (k in keys) {
            if (!obj.has(k) || obj.isNull(k)) continue
            val raw = obj.opt(k)
            if (raw is JSONObject || raw is JSONArray) continue
            val d = obj.optDouble(k, Double.NaN)
            if (!d.isNaN() && d.isFinite() && d >= 0.0) return d
            val s = obj.optString(k, "").trim().removeSuffix("%").trim().toDoubleOrNull()
            if (s != null && s.isFinite() && s >= 0.0) return s
        }
        return null
    }

    private fun optSignedNum(obj: JSONObject, keys: List<String>): Double? {
        for (k in keys) {
            if (!obj.has(k) || obj.isNull(k)) continue
            val raw = obj.opt(k)
            if (raw is JSONObject || raw is JSONArray) continue
            val d = obj.optDouble(k, Double.NaN)
            if (!d.isNaN() && d.isFinite()) return d
            val s = obj.optString(k, "").trim().removeSuffix("%").trim().toDoubleOrNull()
            if (s != null && s.isFinite()) return s
        }
        return null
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