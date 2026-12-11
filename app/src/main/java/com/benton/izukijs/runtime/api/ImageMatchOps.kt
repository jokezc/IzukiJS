package com.benton.izukijs.runtime.api

import android.graphics.Bitmap
import android.graphics.Rect
import com.benton.izukijs.core.log.LogBus
import com.benton.izukijs.core.perf.PerfMetrics
import com.benton.izukijs.developer.DeveloperTuning
import com.benton.izukijs.vision.MatchWindow
import com.benton.izukijs.vision.ResizeInterpolation
import com.benton.izukijs.vision.TemplateImageCache
import com.benton.izukijs.vision.TemplateMatchOptions
import com.benton.izukijs.vision.TemplateMatchPlan
import com.benton.izukijs.vision.TemplatePreprocess
import java.io.File
import java.util.PriorityQueue
import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

/** `images` 找图相关实现（模板匹配、多结果 NMS、进程级模板缓存）。 */
internal class ImageMatchOps(
    private val screenshotProvider: () -> Bitmap?,
    private val logBus: LogBus,
) {

    data class Match(val x: Int, val y: Int, val confidence: Double)

    private data class Candidate(val x: Int, val y: Int, val confidence: Double)

    fun findImageRaw(templatePath: String, threshold: Double): String? =
        findImageRegionRaw(templatePath, threshold, "")

    fun findImageRegionRaw(
        templatePath: String,
        threshold: Double,
        regionJson: String,
    ): String? = findImageRegion(templatePath, threshold, regionJson, TemplateMatchOptions.DEFAULT)

    /** 带扩展选项的找图（预处理 / 分辨率缩放 / 粗搜）；选项为空时与 [findImageRegionRaw] 等价。 */
    fun findImageExRaw(
        templatePath: String,
        threshold: Double,
        regionJson: String,
        optionsJson: String,
    ): String? {
        val options = parseTemplateOptions(optionsJson) ?: return null
        return findImageRegion(templatePath, threshold, regionJson, options)
    }

    private fun findImageRegion(
        templatePath: String,
        threshold: Double,
        regionJson: String,
        options: TemplateMatchOptions,
    ): String? {
        val screen = screenshotProvider() ?: run {
            logBus.warn("找图失败：无法获取屏幕截图")
            return null
        }
        return try {
            val region = parseImageRegion(regionJson, screen.width, screen.height, "找图", logBus)
                ?: return null
            val match = PerfMetrics.measure("image.findImage") {
                matchTemplate(screen, templatePath, threshold, region, 1, options).firstOrNull()
            }
            if (match == null) {
                PerfMetrics.count("image.findImage.miss")
                logBus.debugThrottled("image.findImage", "找图 ${File(templatePath).name} → 未命中 ✗")
                null
            } else {
                PerfMetrics.count("image.findImage.hit")
                logBus.debugThrottled(
                    "image.findImage",
                    "找图 ${File(templatePath).name} → (${match.x}, ${match.y}) " +
                        "置信度 ${match.confidence.confidenceText()} ✓",
                )
                "${match.x},${match.y},${match.confidence}"
            }
        } finally {
            screen.recycle()
        }
    }

    fun findAllImagesRaw(
        templatePath: String,
        threshold: Double,
        regionJson: String,
        limit: Int,
    ): String = findAllImages(templatePath, threshold, regionJson, limit, TemplateMatchOptions.DEFAULT)

    /** 带扩展选项的多结果找图；`coarse` 只对单结果生效，多结果时忽略。 */
    fun findAllImagesExRaw(
        templatePath: String,
        threshold: Double,
        regionJson: String,
        limit: Int,
        optionsJson: String,
    ): String {
        val options = parseTemplateOptions(optionsJson) ?: return "[]"
        return findAllImages(templatePath, threshold, regionJson, limit, options)
    }

    private fun findAllImages(
        templatePath: String,
        threshold: Double,
        regionJson: String,
        limit: Int,
        options: TemplateMatchOptions,
    ): String {
        val screen = screenshotProvider() ?: run {
            logBus.warn("找图失败：无法获取屏幕截图")
            return "[]"
        }
        return try {
            val region = parseImageRegion(regionJson, screen.width, screen.height, "找图", logBus)
                ?: return "[]"
            val matches = PerfMetrics.measure("image.findImage") {
                matchTemplate(screen, templatePath, threshold, region, limit, options)
            }
            logBus.debugThrottled(
                "image.findImage",
                "找图 ${File(templatePath).name} → ${matches.size} 个结果",
            )
            val array = JSONArray()
            matches.forEach { match ->
                array.put(
                    JSONObject().apply {
                        put("x", match.x)
                        put("y", match.y)
                        put("confidence", match.confidence)
                    },
                )
            }
            array.toString()
        } finally {
            screen.recycle()
        }
    }

    fun findImageInRaw(screenPath: String, templatePath: String, threshold: Double): String? {
        val screen = ImageDecode.decode(screenPath, logBus, "找图") ?: return null
        return try {
            val match = matchTemplate(
                screen,
                templatePath,
                threshold,
                Rect(0, 0, screen.width, screen.height),
                1,
            ).firstOrNull()
            if (match == null) {
                PerfMetrics.count("image.findImage.miss")
                return null
            }
            PerfMetrics.count("image.findImage.hit")
            "${match.x},${match.y},${match.confidence}"
        } finally {
            screen.recycle()
        }
    }

    private fun matchTemplate(
        screen: Bitmap,
        templatePath: String,
        threshold: Double,
        region: Rect,
        limit: Int,
        options: TemplateMatchOptions = TemplateMatchOptions.DEFAULT,
    ): List<Match> = PerfMetrics.measure("image.matchTemplate") {
        if (!ImageOpenCv.ensure(logBus)) return emptyList()
        if (!options.isDefault) {
            return matchTemplateWithOptions(screen, templatePath, threshold, region, limit, options)
        }
        val lease = TemplateImageCache.acquire(listOf(templatePath), logBus, "找图")
        val template = lease.mats.firstOrNull()
        if (template == null) {
            TemplateImageCache.release(lease)
            return emptyList()
        }
        var screenMat: Mat? = null
        var regionMat: Mat? = null
        var result: Mat? = null
        try {
            if (template.cols() > region.width() || template.rows() > region.height()) {
                logBus.debug("找图 ${File(templatePath).name} → 跳过：模板大于查找区域 ✗")
                return emptyList()
            }
            screenMat = Mat()
            Utils.bitmapToMat(screen, screenMat)
            // 用 Mat ROI 代替先裁剪 Bitmap：省掉一次整图/区域位图分配与拷贝。
            regionMat = if (region.left == 0 &&
                region.top == 0 &&
                region.width() == screen.width &&
                region.height() == screen.height
            ) {
                screenMat
            } else {
                screenMat.submat(
                    org.opencv.core.Rect(region.left, region.top, region.width(), region.height()),
                )
            }
            result = Mat()
            Imgproc.matchTemplate(regionMat, template, result, Imgproc.TM_CCOEFF_NORMED)
            val max = limit.coerceIn(1, DeveloperTuning.current.maxImageMatches)
            val templateWidth = template.cols()
            val templateHeight = template.rows()
            // 先用一次 native minMaxLoc 快速判断是否有命中；单结果时直接返回。
            val first = Core.minMaxLoc(result)
            if (!first.maxVal.isFinite() || first.maxVal < threshold) return emptyList()
            if (max == 1) {
                return listOf(
                    Match(
                        x = region.left + first.maxLoc.x.toInt() + templateWidth / 2,
                        y = region.top + first.maxLoc.y.toInt() + templateHeight / 2,
                        confidence = first.maxVal,
                    ),
                )
            }
            // 多结果时只扫描一遍匹配矩阵，再做 NMS；避免每个结果都重扫整张图。
            collectMatches(result, region, templateWidth, templateHeight, threshold, max)
        } catch (t: Throwable) {
            logBus.error("图像匹配失败: ${t.message}")
            emptyList()
        } finally {
            result?.release()
            // submat 与 screenMat 共享数据，先释放子矩阵再释放父矩阵。
            if (regionMat !== screenMat) regionMat?.release()
            screenMat?.release()
            TemplateImageCache.release(lease)
        }
    }

    private fun collectMatches(
        result: Mat,
        region: Rect,
        templateWidth: Int,
        templateHeight: Int,
        threshold: Double,
        limit: Int,
    ): List<Match> = runCatching {
        collectMatchesSinglePass(
            result,
            region,
            templateWidth,
            templateHeight,
            threshold,
            limit,
        )
    }.getOrElse {
        logBus.warn("找图多结果扫描失败，回退到逐次匹配: ${it.message}")
        collectMatchesLegacy(
            result,
            region,
            templateWidth,
            templateHeight,
            threshold,
            limit,
        )
    }

    /**
     * 单次扫描匹配矩阵，收集局部极大值后做 NMS。
     *
     * 逐行读取 CV_32F 匹配矩阵，避免为每个结果重复调用 [Core.minMaxLoc] 全图扫描。
     */
    private fun collectMatchesSinglePass(
        result: Mat,
        region: Rect,
        templateWidth: Int,
        templateHeight: Int,
        threshold: Double,
        limit: Int,
    ): List<Match> {
        val resultWidth = result.cols()
        val resultHeight = result.rows()
        if (resultWidth <= 0 || resultHeight <= 0) return emptyList()
        // 按行读取匹配矩阵（CV_32F），只扫描一遍；每行只拷贝一次到小型缓冲。
        val rows = Array(3) { FloatArray(resultWidth) }
        result.get(0, 0, rows[0])
        if (resultHeight > 1) result.get(1, 0, rows[1])
        val maxCandidates = (limit * 4).coerceAtLeast(16)
        val candidates = PriorityQueue<Candidate>(maxCandidates + 1, compareBy { it.confidence })
        for (y in 0 until resultHeight) {
            val current = rows[y % 3]
            val previous = if (y > 0) rows[(y - 1) % 3] else null
            val next = if (y + 1 < resultHeight) rows[(y + 1) % 3] else null
            for (x in 0 until resultWidth) {
                val value = current[x]
                if (!value.isFinite() || value < threshold) continue
                // 只保留局部极大值：左 / 上相等或右 / 下更大时跳过，避免平坦区域产生大量候选。
                if (x > 0 && current[x - 1] >= value) continue
                if (previous != null && previous[x] >= value) continue
                if (x + 1 < resultWidth && current[x + 1] > value) continue
                if (next != null && next[x] > value) continue
                candidates.add(Candidate(x, y, value.toDouble()))
                if (candidates.size > maxCandidates) candidates.poll()
            }
            if (y + 2 < resultHeight) result.get(y + 2, 0, rows[(y + 2) % 3])
        }
        if (candidates.isEmpty()) return emptyList()
        val matches = ArrayList<Match>(limit)
        for (candidate in candidates.sortedByDescending { it.confidence }) {
            if (matches.size >= limit) break
            val centerX = region.left + candidate.x + templateWidth / 2
            val centerY = region.top + candidate.y + templateHeight / 2
            val overlaps = matches.any { existing ->
                abs(existing.x - centerX) < templateWidth &&
                    abs(existing.y - centerY) < templateHeight
            }
            if (!overlaps) {
                matches.add(Match(centerX, centerY, candidate.confidence))
            }
        }
        return matches
    }

    /** 单次扫描失败时的兜底：沿用逐个 minMaxLoc + 区域抑制。 */
    private fun collectMatchesLegacy(
        result: Mat,
        region: Rect,
        templateWidth: Int,
        templateHeight: Int,
        threshold: Double,
        limit: Int,
    ): List<Match> {
        val resultWidth = result.cols()
        val resultHeight = result.rows()
        val matches = ArrayList<Match>(limit)
        while (matches.size < limit) {
            val mm = Core.minMaxLoc(result)
            if (mm.maxVal < threshold) break
            matches.add(
                Match(
                    x = region.left + mm.maxLoc.x.toInt() + templateWidth / 2,
                    y = region.top + mm.maxLoc.y.toInt() + templateHeight / 2,
                    confidence = mm.maxVal,
                ),
            )
            val left = (mm.maxLoc.x - templateWidth / 2).toInt().coerceIn(0, resultWidth - 1)
            val top = (mm.maxLoc.y - templateHeight / 2).toInt().coerceIn(0, resultHeight - 1)
            val right = (mm.maxLoc.x + templateWidth / 2).toInt().coerceIn(0, resultWidth - 1)
            val bottom = (mm.maxLoc.y + templateHeight / 2).toInt().coerceIn(0, resultHeight - 1)
            Imgproc.rectangle(
                result,
                Point(left.toDouble(), top.toDouble()),
                Point(right.toDouble(), bottom.toDouble()),
                Scalar(0.0),
                -1,
            )
        }
        return matches
    }

    // ---- 扩展选项：预处理 / 分辨率缩放 / 粗搜 ----

    private fun parseTemplateOptions(json: String): TemplateMatchOptions? {
        if (json.isBlank()) return TemplateMatchOptions.DEFAULT
        return try {
            val obj = JSONObject(json)
            val preprocessName = obj.optString("preprocess", "")
            val preprocess = TemplatePreprocess.parse(preprocessName) ?: run {
                logBus.warn("找图选项无效：preprocess=$preprocessName（可选 raw / gray / binary）")
                return null
            }
            val margin = obj.optDouble("coarseMargin", TemplateMatchOptions.DEFAULT_COARSE_MARGIN)
            TemplateMatchOptions(
                preprocess = preprocess,
                binaryThreshold = obj.optInt("binaryThreshold", TemplateMatchOptions.DEFAULT_BINARY_THRESHOLD)
                    .coerceIn(0, 255),
                baseWidth = obj.optInt("baseWidth", 0).coerceAtLeast(0),
                coarse = obj.optBoolean("coarse", false),
                coarseMargin = if (margin.isFinite()) margin else TemplateMatchOptions.DEFAULT_COARSE_MARGIN,
            )
        } catch (t: Throwable) {
            logBus.warn("找图选项解析失败: ${t.message}")
            null
        }
    }

    /**
     * 扩展选项的匹配路径。模板的缩放与预处理结果按「路径 + 比例 + 预处理」进入进程级缓存，
     * 屏幕区域每次只做同样的预处理；分数统一使用 TM_CCOEFF_NORMED，与默认路径一致。
     */
    private fun matchTemplateWithOptions(
        screen: Bitmap,
        templatePath: String,
        threshold: Double,
        region: Rect,
        limit: Int,
        options: TemplateMatchOptions,
    ): List<Match> {
        val scale = TemplateMatchPlan.templateScale(screen.width, screen.height, options.baseWidth)
        val variant = TemplateMatchPlan.variantKey(scale, options)
        val lease = TemplateImageCache.acquireVariant(templatePath, variant, logBus, "找图") { base ->
            deriveTemplate(base, scale, options)
        }
        val template = lease.mats.firstOrNull()
        if (template == null) {
            TemplateImageCache.release(lease)
            return emptyList()
        }
        var screenMat: Mat? = null
        var regionMat: Mat? = null
        try {
            if (template.cols() > region.width() || template.rows() > region.height()) {
                logBus.debug("找图 ${File(templatePath).name} → 跳过：缩放后模板大于查找区域 ✗")
                return emptyList()
            }
            screenMat = Mat()
            Utils.bitmapToMat(screen, screenMat)
            regionMat = screenMat.submat(
                org.opencv.core.Rect(region.left, region.top, region.width(), region.height()),
            )
            val useCoarse = options.coarse &&
                limit <= 1 &&
                TemplateMatchPlan.coarseUsable(template.cols(), template.rows(), region.width(), region.height())
            return if (useCoarse) {
                coarseMatch(regionMat, templatePath, variant, scale, template, region, threshold, options)
            } else {
                preparedMatch(regionMat, template, region, threshold, limit, options)
            }
        } catch (t: Throwable) {
            logBus.error("图像匹配失败: ${t.message}")
            return emptyList()
        } finally {
            regionMat?.release()
            screenMat?.release()
            TemplateImageCache.release(lease)
        }
    }

    /** 在 [source]（RGBA，坐标原点为 [offset] 左上角）上用已预处理的 [template] 做一次完整匹配。 */
    private fun preparedMatch(
        source: Mat,
        template: Mat,
        offset: Rect,
        threshold: Double,
        limit: Int,
        options: TemplateMatchOptions,
    ): List<Match> {
        val prepared = preprocess(source, options)
        val result = Mat()
        try {
            Imgproc.matchTemplate(prepared, template, result, Imgproc.TM_CCOEFF_NORMED)
            val first = Core.minMaxLoc(result)
            if (!first.maxVal.isFinite() || first.maxVal < threshold) return emptyList()
            val max = limit.coerceIn(1, DeveloperTuning.current.maxImageMatches)
            if (max == 1) {
                return listOf(
                    Match(
                        x = offset.left + first.maxLoc.x.toInt() + template.cols() / 2,
                        y = offset.top + first.maxLoc.y.toInt() + template.rows() / 2,
                        confidence = first.maxVal,
                    ),
                )
            }
            return collectMatches(result, offset, template.cols(), template.rows(), threshold, max)
        } finally {
            result.release()
            if (prepared !== source) prepared.release()
        }
    }

    /**
     * 粗搜 + 复核：先在 [TemplateMatchPlan.COARSE_SCALE] 缩小图上找最佳位置，粗搜分数低于
     * 「阈值 - coarseMargin」直接判未命中；否则只在候选附近的小窗口内按原尺寸复核，
     * 最终分数与阈值比较的始终是全尺寸结果。
     */
    private fun coarseMatch(
        regionMat: Mat,
        templatePath: String,
        variant: String,
        scale: Double,
        template: Mat,
        region: Rect,
        threshold: Double,
        options: TemplateMatchOptions,
    ): List<Match> {
        val coarseScale = TemplateMatchPlan.COARSE_SCALE
        val coarseLease = TemplateImageCache.acquireVariant(
            templatePath,
            "$variant|coarse=$coarseScale",
            logBus,
            "找图",
        ) { base -> deriveTemplate(base, scale * coarseScale, options) }
        val coarseTemplate = coarseLease.mats.firstOrNull()
        var small: Mat? = null
        var smallPrepared: Mat? = null
        var result: Mat? = null
        var window: Mat? = null
        try {
            if (coarseTemplate == null) {
                return preparedMatch(regionMat, template, region, threshold, 1, options)
            }
            small = resize(regionMat, coarseScale)
            smallPrepared = preprocess(small, options)
            if (coarseTemplate.cols() > smallPrepared.cols() || coarseTemplate.rows() > smallPrepared.rows()) {
                return preparedMatch(regionMat, template, region, threshold, 1, options)
            }
            result = Mat()
            Imgproc.matchTemplate(smallPrepared, coarseTemplate, result, Imgproc.TM_CCOEFF_NORMED)
            val best = Core.minMaxLoc(result)
            val gate = TemplateMatchPlan.coarseThreshold(threshold, options.coarseMargin)
            if (!best.maxVal.isFinite() || best.maxVal < gate) {
                PerfMetrics.count("image.findImage.coarseReject")
                return emptyList()
            }
            val win: MatchWindow = TemplateMatchPlan.verifyWindow(
                coarseX = best.maxLoc.x.toInt(),
                coarseY = best.maxLoc.y.toInt(),
                coarseScale = coarseScale,
                templateWidth = template.cols(),
                templateHeight = template.rows(),
                regionWidth = region.width(),
                regionHeight = region.height(),
            ) ?: return emptyList()
            window = regionMat.submat(org.opencv.core.Rect(win.x, win.y, win.width, win.height))
            val offset = Rect(
                region.left + win.x,
                region.top + win.y,
                region.left + win.x + win.width,
                region.top + win.y + win.height,
            )
            return preparedMatch(window, template, offset, threshold, 1, options)
        } finally {
            window?.release()
            result?.release()
            if (smallPrepared !== small) smallPrepared?.release()
            if (small !== regionMat) small?.release()
            TemplateImageCache.release(coarseLease)
        }
    }

    /** 由缓存中的 RGBA 原模板生成「缩放 + 预处理」后的新 Mat（不会返回 [base] 本身）。 */
    private fun deriveTemplate(base: Mat, scale: Double, options: TemplateMatchOptions): Mat {
        val resized = resize(base, scale)
        val prepared = preprocess(resized, options)
        if (resized !== base && prepared !== resized) resized.release()
        return if (prepared === base) base.clone() else prepared
    }

    /** 缩小用 INTER_AREA，放大用 INTER_CUBIC；比例约等于 1 时返回 [source] 本身。 */
    private fun resize(source: Mat, scale: Double): Mat {
        val interpolation = when (TemplateMatchPlan.interpolation(scale)) {
            ResizeInterpolation.NONE -> return source
            ResizeInterpolation.AREA -> Imgproc.INTER_AREA
            ResizeInterpolation.CUBIC -> Imgproc.INTER_CUBIC
        }
        val (width, height) = TemplateMatchPlan.scaledSize(source.cols(), source.rows(), scale)
        val target = Mat()
        Imgproc.resize(source, target, Size(width.toDouble(), height.toDouble()), 0.0, 0.0, interpolation)
        return target
    }

    /** RGBA 输入；RAW 返回 [source] 本身，其余返回新分配的单通道 Mat。 */
    private fun preprocess(source: Mat, options: TemplateMatchOptions): Mat {
        if (options.preprocess == TemplatePreprocess.RAW) return source
        val gray = Mat()
        Imgproc.cvtColor(source, gray, Imgproc.COLOR_RGBA2GRAY)
        if (options.preprocess == TemplatePreprocess.BINARY) {
            Imgproc.threshold(gray, gray, options.binaryThreshold.toDouble(), 255.0, Imgproc.THRESH_BINARY)
        }
        return gray
    }
}
