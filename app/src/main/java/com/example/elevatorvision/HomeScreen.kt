package com.example.elevatorvision

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.CenterFocusStrong
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.elevatorvision.kijun.KijunDownloadProgress
import com.example.elevatorvision.ui.theme.LocalElevatorColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 검사기준 오프라인 저장본 상태 (첫 화면 오른쪽 위 배지) */
enum class KijunStatus(val text: String) {
    LATEST("검사기준 저장본 최신"),
    SAVED("검사기준 저장본 있음"),
    PARTIAL("저장본 일부만 있음"),
    NONE("검사기준 저장본 없음"),
    UPDATING("저장본 업데이트 중")
}

@Composable
fun HomeScreen(
    kijunStatus: KijunStatus,
    kijunProgress: KijunDownloadProgress? = null,
    onToggleTheme: () -> Unit,
    onUpdateKijun: () -> Unit,
    onStartLive: () -> Unit,
    onOpenSearch: () -> Unit,
    onOpenStorage: () -> Unit,
    onOpenSession: (String) -> Unit,
    updateControl: @Composable (Modifier) -> Unit = {}
) {
    val colors = LocalElevatorColors.current
    val context = LocalContext.current
    val recent by produceState<List<SavedSession>>(initialValue = emptyList()) {
        value = withContext(Dispatchers.IO) { SessionStore.loadAll(context).take(2) }
    }
    val fmt = remember { SimpleDateFormat("M월 d일 (E) HH:mm", Locale.KOREA) }
    val statusColor = when (kijunStatus) {
        KijunStatus.LATEST -> colors.green
        KijunStatus.PARTIAL, KijunStatus.NONE -> colors.orange
        KijunStatus.SAVED, KijunStatus.UPDATING -> colors.blue
    }
    val latestInLightTheme = colors.light && kijunStatus == KijunStatus.LATEST
    val nextTheme = if (colors.light) "다크 모드" else "라이트 모드"
    val updating = kijunStatus == KijunStatus.UPDATING
    val statusBadgeText = when {
        updating && kijunProgress != null && kijunProgress.total > 0 -> "업데이트 ${kijunProgress.percent}%"
        updating -> "저장본 확인 중"
        else -> kijunStatus.text
    }

    // 화면이 작으면 스크롤, 크면 아래 꼬리말이 화면 맨 아래에 붙는다
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.systemBars)
    ) {
        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .heightIn(min = maxHeight)
                .padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(28.dp)) {
                // 머리줄: 로고 + 이름 / 저장본 상태
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.surface)
                            .border(1.dp, colors.outline, RoundedCornerShape(12.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        Image(
                            painter = painterResource(id = R.drawable.logo_icon),
                            contentDescription = "한국승강기안전공단 로고",
                            modifier = Modifier.size(24.dp)
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            "ElevatorVision",
                            color = colors.textPrimary,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.ExtraBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            "한국승강기안전공단",
                            color = colors.textSecondary,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(if (latestInLightTheme) colors.greenSoft else colors.surface)
                            .border(1.dp, if (latestInLightTheme) colors.greenSoft else colors.outline, RoundedCornerShape(999.dp))
                            .clickable(
                                enabled = !updating,
                                onClickLabel = "오프라인 저장본 업데이트",
                                role = Role.Button,
                                onClick = onUpdateKijun
                            )
                            .heightIn(min = 44.dp)
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (updating) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(12.dp),
                                color = statusColor,
                                strokeWidth = 1.5.dp
                            )
                        } else {
                            Icon(
                                Icons.Filled.Refresh,
                                contentDescription = null,
                                tint = statusColor,
                                modifier = Modifier.size(13.dp)
                            )
                        }
                        Spacer(Modifier.width(6.dp))
                        Text(statusBadgeText, color = if (latestInLightTheme) statusColor else colors.textMuted, fontSize = 12.sp)
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            "무엇을 하시겠어요?",
                            modifier = Modifier.weight(1f),
                            color = colors.textPrimary,
                            fontSize = 26.sp,
                            fontWeight = FontWeight.ExtraBold
                        )
                        Row(
                            modifier = Modifier
                                .heightIn(min = 44.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .background(colors.blueSoft)
                                .clickable(role = Role.Button, onClick = onToggleTheme)
                                .padding(horizontal = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                if (colors.light) Icons.Filled.DarkMode else Icons.Filled.LightMode,
                                contentDescription = null,
                                modifier = Modifier.size(15.dp),
                                tint = colors.blueText
                            )
                            Text(nextTheme, color = colors.blueText, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                        }
                    }
                    Text("인터넷이 없는 현장에서도 그대로 쓸 수 있습니다.", color = colors.textSecondary, fontSize = 14.sp)
                }

                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    // AI 실시간 부품 인식 (큰 카드)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 196.dp)
                            .clip(RoundedCornerShape(22.dp))
                            .background(colors.accentCard)
                            .clickable(onClick = onStartLive)
                            .padding(22.dp),
                        verticalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Box(
                                modifier = Modifier
                                    .size(52.dp)
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(Color.White.copy(alpha = 0.18f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(Icons.Filled.CenterFocusStrong, contentDescription = null, tint = Color.White, modifier = Modifier.size(28.dp))
                            }
                            Text(
                                "카메라",
                                color = Color.White,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(Color.Black.copy(alpha = 0.22f))
                                    .padding(horizontal = 10.dp, vertical = 5.dp)
                            )
                        }
                        Spacer(Modifier.height(18.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("AI 실시간 부품 인식", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.ExtraBold)
                            Text(
                                "카메라로 비추면 부품을 찾아 표시하고, 누르면 그 부품의 검사기준을 보여 줍니다.",
                                color = Color(0xFFEAF5FE),
                                fontSize = 14.sp,
                                lineHeight = 21.sp
                            )
                        }
                    }

                    // 검사기준 검색
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 104.dp)
                            .clip(RoundedCornerShape(22.dp))
                            .background(colors.surface)
                            .border(1.dp, colors.outline, RoundedCornerShape(22.dp))
                            .clickable(onClick = onOpenSearch)
                            .padding(horizontal = 22.dp, vertical = 20.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(52.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .background(if (colors.light) colors.offlineBg else colors.surfaceVariant),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Filled.Search, contentDescription = null, tint = colors.orange, modifier = Modifier.size(26.dp))
                        }
                        Spacer(Modifier.width(16.dp))
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("검사기준 검색", color = colors.textPrimary, fontSize = 19.sp, fontWeight = FontWeight.ExtraBold)
                            val searchSubtitle = when {
                                updating && kijunProgress != null && kijunProgress.total > 0 ->
                                    "오프라인 기준·그림 받는 중 · ${kijunProgress.completed} / ${kijunProgress.total} (${kijunProgress.percent}%)"
                                updating ->
                                    "최신 검사기준 목록을 확인하는 중입니다..."
                                kijunStatus == KijunStatus.PARTIAL ->
                                    "본문만 저장됨 · 위 버튼을 눌러 그림까지 받으세요."
                                else ->
                                    "검사기준 통합검색 사이트를 엽니다."
                            }
                            Text(searchSubtitle, color = colors.textSecondary, fontSize = 13.sp)
                            if (updating) {
                                Spacer(Modifier.height(2.dp))
                                if (kijunProgress != null && kijunProgress.total > 0) {
                                    LinearProgressIndicator(
                                        progress = { kijunProgress.fraction },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(4.dp)
                                            .clip(RoundedCornerShape(999.dp)),
                                        color = colors.blue,
                                        trackColor = colors.outline
                                    )
                                } else {
                                    LinearProgressIndicator(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(4.dp)
                                            .clip(RoundedCornerShape(999.dp)),
                                        color = colors.blue,
                                        trackColor = colors.outline
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.width(12.dp))
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = colors.textSecondary)
                    }
                }

                // 최근 저장한 검사
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("최근 저장한 검사", color = colors.textPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        Text(
                            "저장소 전체 보기",
                            color = colors.blueText,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable(onClick = onOpenStorage)
                                .padding(horizontal = 4.dp, vertical = 4.dp)
                        )
                    }
                    if (recent.isEmpty()) {
                        Text(
                            "아직 저장한 검사가 없습니다. 부품 인식 화면에서 촬영한 뒤 저장하면 여기에 보입니다.",
                            color = colors.textSecondary,
                            fontSize = 13.sp,
                            lineHeight = 19.sp,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(colors.surface)
                                .padding(14.dp)
                        )
                    }
                    recent.forEach { s ->
                        val thumb by produceState<Bitmap?>(initialValue = null, key1 = s.imageFile.absolutePath) {
                            value = withContext(Dispatchers.IO) { SessionStore.decodeThumbnail(s.imageFile.absolutePath, 160) }
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(colors.surface)
                                .clickable { onOpenSession(s.id) }
                                .padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(colors.surfaceVariant)
                            ) {
                                thumb?.let {
                                    Image(it.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                                }
                            }
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(
                                    partsSummary(s.detections),
                                    color = colors.textPrimary,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text("${fmt.format(Date(s.timestamp))} · 부품 ${s.detections.size}건", color = colors.textSecondary, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(top = 28.dp)
            ) {
                updateControl(Modifier.fillMaxWidth())
                Row(Modifier.fillMaxWidth()) {
                    Text("KoELSA · Korea Elevator Safety Agency", color = colors.textSecondary, fontSize = 12.sp, modifier = Modifier.weight(1f))
                    Text("v${BuildConfig.VERSION_NAME}", color = colors.textSecondary, fontSize = 12.sp)
                }
            }
        }
    }
}
