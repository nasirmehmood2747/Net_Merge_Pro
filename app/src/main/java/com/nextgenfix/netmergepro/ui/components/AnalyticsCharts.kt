package com.nextgenfix.netmergepro.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material.icons.rounded.PieChart
import androidx.compose.material.icons.rounded.ShowChart
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nextgenfix.netmergepro.R
import com.nextgenfix.netmergepro.analytics.AggregatedUsagePoint
import com.nextgenfix.netmergepro.analytics.HistoricalNetworkShare
import com.nextgenfix.netmergepro.model.NetworkType
import com.nextgenfix.netmergepro.ui.theme.MetricTextStyles
import com.nextgenfix.netmergepro.ui.theme.NetMergeTheme

/**
 * Donut chart + horizontal share bars showing measured VPN-forwarded traffic share
 * across Wi-Fi, Cellular, and Ethernet. Renders an honest empty state when total bytes == 0.
 */
@Composable
fun NetworkDistributionDonutCard(
    shares: List<HistoricalNetworkShare>,
    modifier: Modifier = Modifier
) {
    val colors = NetMergeTheme.colors
    val totalBytes = shares.sumOf { it.totalBytes }
    val wifiColor = colors.downloadAccent
    val mobileColor = colors.uploadAccent
    val ethernetColor = MaterialTheme.colorScheme.tertiary

    fun colorFor(type: NetworkType): Color = when (type) {
        NetworkType.WIFI -> wifiColor
        NetworkType.MOBILE -> mobileColor
        NetworkType.ETHERNET -> ethernetColor
    }

    fun labelResFor(type: NetworkType): Int = when (type) {
        NetworkType.WIFI -> R.string.network_wifi
        NetworkType.MOBILE -> R.string.network_mobile
        NetworkType.ETHERNET -> R.string.network_ethernet
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("stats_donut_card"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, colors.cardBorder),
        tonalElevation = 1.dp
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = stringResource(id = R.string.stats_chart_donut_title),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(14.dp))

            if (totalBytes <= 0L) {
                EmptyAnalyticsChartState(
                    icon = Icons.Rounded.PieChart,
                    title = stringResource(id = R.string.stats_distribution_title),
                    body = stringResource(id = R.string.stats_distribution_empty),
                    heightDp = 150
                )
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Box(
                        modifier = Modifier.size(120.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            val stroke = 20.dp.toPx()
                            val inset = stroke / 2f
                            val arcSize = Size(size.width - stroke, size.height - stroke)
                            val topLeft = Offset(inset, inset)
                            drawArc(
                                color = colors.chartGrid.copy(alpha = 0.35f),
                                startAngle = 0f,
                                sweepAngle = 360f,
                                useCenter = false,
                                topLeft = topLeft,
                                size = arcSize,
                                style = Stroke(width = stroke)
                            )
                            var startAngle = -90f
                            shares.forEach { share ->
                                if (share.totalBytes > 0L) {
                                    val sweep = (share.totalBytes.toFloat() / totalBytes.toFloat()) * 360f
                                    drawArc(
                                        color = colorFor(share.networkType),
                                        startAngle = startAngle,
                                        sweepAngle = sweep.coerceAtLeast(1f),
                                        useCenter = false,
                                        topLeft = topLeft,
                                        size = arcSize,
                                        style = Stroke(width = stroke, cap = StrokeCap.Butt)
                                    )
                                    startAngle += sweep
                                }
                            }
                        }
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                text = MetricFormatter.formatBytes(totalBytes, "0 B"),
                                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1
                            )
                            Text(
                                text = "VPN",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        shares.forEach { share ->
                            val pct = share.sharePercent ?: 0f
                            val barColor = colorFor(share.networkType)
                            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Box(
                                            modifier = Modifier
                                                .size(8.dp)
                                                .clip(CircleShape)
                                                .background(barColor)
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(
                                            text = stringResource(id = labelResFor(share.networkType)),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                    }
                                    Text(
                                        text = if (share.sharePercent != null) {
                                            "${String.format(java.util.Locale.US, "%.1f", pct)}% · ${MetricFormatter.formatBytes(share.totalBytes, "0 B")}"
                                        } else {
                                            stringResource(id = R.string.stats_share_unavailable)
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(6.dp)
                                        .clip(CircleShape)
                                        .background(colors.chartGrid.copy(alpha = 0.35f))
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth(fraction = (pct / 100f).coerceIn(0f, 1f))
                                            .height(6.dp)
                                            .clip(CircleShape)
                                            .background(barColor)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Stacked bar chart of real measured VPN-forwarded data consumption per bucket.
 */
@Composable
fun DataConsumptionBarChartCard(
    points: List<AggregatedUsagePoint>,
    modifier: Modifier = Modifier
) {
    val colors = NetMergeTheme.colors
    val wifiColor = colors.downloadAccent
    val mobileColor = colors.uploadAccent
    val ethernetColor = MaterialTheme.colorScheme.tertiary
    val gridColor = colors.chartGrid
    val hasData = points.any { it.totalBytes > 0L }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("stats_consumption_bar_card"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, colors.cardBorder),
        tonalElevation = 1.dp
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(id = R.string.stats_chart_consumption_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    MiniLegendDot("Wi-Fi", wifiColor)
                    MiniLegendDot("Cell", mobileColor)
                    MiniLegendDot("Eth", ethernetColor)
                }
            }
            Spacer(modifier = Modifier.height(12.dp))

            if (!hasData) {
                EmptyAnalyticsChartState(
                    icon = Icons.Rounded.BarChart,
                    title = stringResource(id = R.string.stats_chart_consumption_title),
                    body = stringResource(id = R.string.stats_chart_consumption_empty),
                    heightDp = 170
                )
            } else {
                val maxTotal = points.maxOf { it.totalBytes }.coerceAtLeast(1L)
                val visiblePoints = points.takeLast(14)

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(176.dp)
                        .clip(MaterialTheme.shapes.small)
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f))
                ) {
                    Canvas(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 12.dp, vertical = 14.dp)
                    ) {
                        val dash = PathEffect.dashPathEffect(floatArrayOf(8f, 8f), 0f)
                        for (i in 0..3) {
                            val y = size.height * (i / 3f)
                            drawLine(
                                color = gridColor.copy(alpha = if (i == 3) 0.9f else 0.5f),
                                start = Offset(0f, y),
                                end = Offset(size.width, y),
                                strokeWidth = if (i == 3) 2f else 1f,
                                pathEffect = if (i == 3) null else dash
                            )
                        }

                        val slotWidth = size.width / visiblePoints.size.coerceAtLeast(1)
                        val barWidth = (slotWidth * 0.62f).coerceIn(6f, 38f)
                        val radius = CornerRadius(4f, 4f)

                        visiblePoints.forEachIndexed { idx, p ->
                            val x = idx * slotWidth + (slotWidth - barWidth) / 2f
                            var bottomY = size.height

                            val segments = listOf(
                                p.wifiBytes to wifiColor,
                                p.mobileBytes to mobileColor,
                                p.ethernetBytes to ethernetColor
                            )
                            segments.forEach { (bytes, segColor) ->
                                if (bytes > 0L) {
                                    val h = ((bytes.toFloat() / maxTotal.toFloat()) * size.height)
                                        .coerceAtLeast(2f)
                                    val topY = (bottomY - h).coerceAtLeast(0f)
                                    drawRoundRect(
                                        color = segColor,
                                        topLeft = Offset(x, topY),
                                        size = Size(barWidth, (bottomY - topY).coerceAtLeast(1f)),
                                        cornerRadius = radius
                                    )
                                    bottomY = topY
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = visiblePoints.firstOrNull()?.label.orEmpty(),
                        style = MetricTextStyles.AxisLabel,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = "Max: ${MetricFormatter.formatBytes(maxTotal, "0 B")}",
                        style = MetricTextStyles.AxisLabel,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = visiblePoints.lastOrNull()?.label.orEmpty(),
                        style = MetricTextStyles.AxisLabel,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

/**
 * Historical average download/upload speed line chart from persisted speed samples.
 */
@Composable
fun HistoricalSpeedChartCard(
    points: List<AggregatedUsagePoint>,
    modifier: Modifier = Modifier
) {
    val colors = NetMergeTheme.colors
    val downloadColor = colors.downloadAccent
    val uploadColor = colors.uploadAccent
    val gridColor = colors.chartGrid
    val measured = points.filter { it.avgDownloadBps > 0L || it.avgUploadBps > 0L || it.maxDownloadBps > 0L || it.maxUploadBps > 0L }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("stats_hist_speed_card"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, colors.cardBorder),
        tonalElevation = 1.dp
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(id = R.string.stats_chart_hist_speed_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    MiniLegendDot(stringResource(id = R.string.traffic_download_label), downloadColor)
                    MiniLegendDot(stringResource(id = R.string.traffic_upload_label), uploadColor)
                }
            }
            Spacer(modifier = Modifier.height(12.dp))

            if (measured.size < 2) {
                EmptyAnalyticsChartState(
                    icon = Icons.Rounded.ShowChart,
                    title = stringResource(id = R.string.stats_chart_hist_speed_title),
                    body = stringResource(id = R.string.stats_chart_hist_speed_empty),
                    heightDp = 160
                )
            } else {
                val maxBps = measured.maxOf { maxOf(it.avgDownloadBps, it.avgUploadBps) }.coerceAtLeast(1L)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(166.dp)
                        .clip(MaterialTheme.shapes.small)
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f))
                ) {
                    Canvas(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 12.dp, vertical = 14.dp)
                    ) {
                        val dash = PathEffect.dashPathEffect(floatArrayOf(8f, 8f), 0f)
                        for (i in 0..3) {
                            val y = size.height * (i / 3f)
                            drawLine(
                                color = gridColor.copy(alpha = if (i == 3) 0.9f else 0.5f),
                                start = Offset(0f, y),
                                end = Offset(size.width, y),
                                strokeWidth = if (i == 3) 2f else 1f,
                                pathEffect = if (i == 3) null else dash
                            )
                        }
                        val stepX = size.width / (measured.size - 1).toFloat()
                        val dlPath = Path()
                        val ulPath = Path()
                        measured.forEachIndexed { idx, p ->
                            val x = idx * stepX
                            val dlY = size.height - (p.avgDownloadBps.toFloat() / maxBps) * size.height
                            val ulY = size.height - (p.avgUploadBps.toFloat() / maxBps) * size.height
                            if (idx == 0) {
                                dlPath.moveTo(x, dlY)
                                ulPath.moveTo(x, ulY)
                            } else {
                                dlPath.lineTo(x, dlY)
                                ulPath.lineTo(x, ulY)
                            }
                        }
                        drawPath(dlPath, downloadColor, style = Stroke(width = 4f, cap = StrokeCap.Round))
                        drawPath(ulPath, uploadColor, style = Stroke(width = 3.5f, cap = StrokeCap.Round))
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = measured.first().label,
                        style = MetricTextStyles.AxisLabel,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = "Peak avg: ${MetricFormatter.formatSpeedBps(maxBps)}",
                        style = MetricTextStyles.AxisLabel,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = measured.last().label,
                        style = MetricTextStyles.AxisLabel,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun EmptyAnalyticsChartState(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    body: String,
    heightDp: Int
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(heightDp.dp)
            .clip(MaterialTheme.shapes.small)
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                modifier = Modifier.size(28.dp)
            )
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center
            )
            Text(
                text = body,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
private fun MiniLegendDot(label: String, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(color)
        )
        Spacer(modifier = Modifier.width(4.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
