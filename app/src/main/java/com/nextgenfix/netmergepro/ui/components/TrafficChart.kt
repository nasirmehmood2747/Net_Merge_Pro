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
import androidx.compose.material.icons.rounded.ShowChart
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.nextgenfix.netmergepro.R
import com.nextgenfix.netmergepro.model.TrafficDataPoint
import com.nextgenfix.netmergepro.ui.theme.MetricTextStyles
import com.nextgenfix.netmergepro.ui.theme.NetMergeTheme

/**
 * 60-second throughput history chart built with Compose Canvas.
 * Displays an honest empty state when [samples] is empty (Phase 1 default).
 */
@Composable
fun TrafficHistoryChartCard(
    samples: List<TrafficDataPoint>,
    modifier: Modifier = Modifier
) {
    val colors = NetMergeTheme.colors
    val gridColor = colors.chartGrid
    val downloadColor = colors.downloadAccent
    val uploadColor = colors.uploadAccent

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("traffic_history_chart_card"),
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
                    text = stringResource(id = R.string.stats_graph_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    ChartLegendDot(
                        label = stringResource(id = R.string.traffic_download_label),
                        color = downloadColor
                    )
                    ChartLegendDot(
                        label = stringResource(id = R.string.traffic_upload_label),
                        color = uploadColor
                    )
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(210.dp)
                    .clip(MaterialTheme.shapes.small)
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)),
                contentAlignment = Alignment.Center
            ) {
                Canvas(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 12.dp, vertical = 14.dp)
                ) {
                    val horizontalLines = 4
                    val verticalLines = 4
                    val dashEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 8f), 0f)

                    for (i in 0..horizontalLines) {
                        val y = size.height * (i.toFloat() / horizontalLines)
                        drawLine(
                            color = gridColor,
                            start = Offset(0f, y),
                            end = Offset(size.width, y),
                            strokeWidth = if (i == horizontalLines) 2f else 1f,
                            pathEffect = if (i == horizontalLines) null else dashEffect
                        )
                    }

                    for (j in 0..verticalLines) {
                        val x = size.width * (j.toFloat() / verticalLines)
                        drawLine(
                            color = gridColor.copy(alpha = 0.65f),
                            start = Offset(x, 0f),
                            end = Offset(x, size.height),
                            strokeWidth = 1f,
                            pathEffect = dashEffect
                        )
                    }

                    // Draw real curves only when live samples exist (Phase 2+).
                    if (samples.size >= 2) {
                        val maxBps = samples.maxOf { maxOf(it.downloadBps, it.uploadBps) }
                            .coerceAtLeast(1L)
                        val stepX = size.width / (samples.size - 1).toFloat()

                        val downloadPath = Path()
                        val uploadPath = Path()

                        samples.forEachIndexed { index, point ->
                            val x = index * stepX
                            val dlY = size.height - (point.downloadBps.toFloat() / maxBps) * size.height
                            val ulY = size.height - (point.uploadBps.toFloat() / maxBps) * size.height
                            if (index == 0) {
                                downloadPath.moveTo(x, dlY)
                                uploadPath.moveTo(x, ulY)
                            } else {
                                downloadPath.lineTo(x, dlY)
                                uploadPath.lineTo(x, ulY)
                            }
                        }

                        drawPath(
                            path = downloadPath,
                            color = downloadColor,
                            style = Stroke(width = 4f, cap = StrokeCap.Round)
                        )
                        drawPath(
                            path = uploadPath,
                            color = uploadColor,
                            style = Stroke(width = 3.5f, cap = StrokeCap.Round)
                        )
                    }
                }

                if (samples.isEmpty()) {
                    Column(
                        modifier = Modifier.padding(horizontal = 24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ShowChart,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                            modifier = Modifier.size(30.dp)
                        )
                        Text(
                            text = stringResource(id = R.string.stats_graph_empty_title),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            textAlign = TextAlign.Center
                        )
                        Text(
                            text = stringResource(id = R.string.stats_graph_empty_body),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                listOf(
                    R.string.stats_axis_60s,
                    R.string.stats_axis_45s,
                    R.string.stats_axis_30s,
                    R.string.stats_axis_15s,
                    R.string.stats_axis_now
                ).forEach { labelRes ->
                    Text(
                        text = stringResource(id = labelRes),
                        style = MetricTextStyles.AxisLabel,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun ChartLegendDot(
    label: String,
    color: Color
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(color)
        )
        Spacer(modifier = Modifier.width(5.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
