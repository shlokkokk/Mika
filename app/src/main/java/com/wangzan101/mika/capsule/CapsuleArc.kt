package com.wangzan101.mika.capsule

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.node.RootForTest
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityManager
import android.view.View
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import com.wangzan101.mika.capsule.region.pressOrHold
import com.wangzan101.mika.capsule.region.RegionCopy
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wangzan101.mika.R
import com.wangzan101.mika.i18n.tr
import com.wangzan101.mika.ui.theme.MikaIcons
import com.wangzan101.mika.ui.theme.MikaMotion
import com.wangzan101.mika.ui.theme.MikaShapes
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.ui.theme.animationsOff
import kotlin.math.ceil

// 胶囊:扇形入口的界面
/**
 * 扇形那一块窗口里:扇形开着时是一圈入口,正在收起时按钮缩回胶囊,收起后什么都没有(窗口同时显式藏起来,见 [syncWindowVisibility])。
 */
@Composable
internal fun CapsuleController.ArcOverlay() {
    if (!arcOpen) return
    val frame = arcFrame ?: return
    val view = LocalView.current
    MikaTheme(reduceMotion = animationsOff(context)) {
        ArcContent(
            arcItems, frame, closing = arcClosing, onItem = ::onArcItem, onItemLong = ::onArcItemLong,
            onClose = { closeArc() }, onClosed = ::arcClosed, onShown = { focusFirstArcEntry(view) },
        )
    }
}

/**
 * 扇形的样子(不碰控制器):[items] 从上到下,第 i 个的按钮中心在 [frame] 的第 i 个位置,标签在按钮靠屏幕里的那一侧、隔 8dp,
 * 放不下时截断。状态入口用主题色底(办好了用绿色底),「问这一屏」实心主题色,隐藏最淡;按钮有自己的底色,深浅色下都看得清。
 * 点一个入口(按钮或它的标签)交给 [onItem];点在这块里别的地方(包括胶囊让开后留下的那块,见 [ArcFrame.cover])交给 [onClose],
 * 这一下由窗口接住,不传给下面的 App。
 * 读屏下每个入口是一个按钮,读标签全文(含状态入口的任务名),按从上到下的顺序;每个上面另有一个「收起」操作。
 * 展开时按钮从胶囊中心依次长出来([ArcFrame.from]),都到位后调 [onShown](读屏焦点放到第一个入口上,见 [focusFirstArcEntry]);
 * [closing] 时倒着缩回去,缩完交给 [onClosed],这时点按钮不算。
 * 减少动态效果时直接出现、直接收起。
 */
@Composable
internal fun ArcContent(
    items: List<ArcItem>, frame: ArcFrame, onItem: (ArcItem) -> Unit, onClose: () -> Unit,
    closing: Boolean = false, onClosed: () -> Unit = {}, onShown: () -> Unit = {},
    onItemLong: ((ArcItem) -> Unit)? = null,
) {
    if (items.isEmpty() || items.size != frame.spots.size) return
    val still = MikaTheme.reduceMotion
    val shown = remember { Animatable(if (still) 1f else 0f) }
    val total = ARC_IN_MS + ARC_STAGGER_MS * (items.size - 1).coerceAtLeast(0)
    val pick by rememberUpdatedState(onItem)
    val longPick by rememberUpdatedState(onItemLong)
    val done by rememberUpdatedState(onClosed)
    val shut by rememberUpdatedState(closing)
    val dismiss by rememberUpdatedState(onClose)
    val ready by rememberUpdatedState(onShown)
    LaunchedEffect(closing) {
        if (!closing) {
            // 收到一半又展开:从此刻的大小接着长,剩下的路按比例走
            runOverlayOpen(still) { shown.animateTo(1f, tween((total * (1f - shown.value)).toInt(), easing = LinearEasing)) }
            // 帧停了(浮层收不到下一帧)时上面走不完:直接到位,不留一圈看不见却点得到的按钮
            shown.snapTo(1f)
            // 到位的这一帧画出来、读屏那边的树跟上了,再把读屏焦点挪过来(看不见的按钮读屏摸不到)
            withFrameNanos { }
            ready()
        } else {
            runOverlayClose(still) {
                shown.animateTo(0f, tween((ARC_OUT_MS * shown.value).toInt(), easing = LinearEasing))
                // 完全看不见的那一帧先画出来,再藏窗口,不留一帧半透明的按钮
                withFrameNanos { }
            }
            // 帧停了也不把中间帧留在屏上
            shown.snapTo(0f)
            done()
        }
    }
    val tap = { item: ArcItem -> if (!shut) pick(item) }
    val density = LocalDensity.current.density
    val pad = with(LocalDensity.current) { CapsuleShadowRoom.roundToPx() }
    val right = frame.side == DockSide.Right
    val close = CustomAccessibilityAction(CardCopy.COLLAPSE) { dismiss(); true }
    val maxDockWidthDp = with(LocalDensity.current) {
        (frame.reach - pad * 2).coerceAtLeast(180 * density.toInt()).toDp().coerceAtMost(276.dp)
    }
    val minDockWidthDp = minOf(212.dp, maxDockWidthDp)
    val statuses = items.filter { it is ArcItem.Status || it is ArcItem.Result }
    val slots = items.filterIsInstance<ArcItem.Slot>()
    val settingsItem = items.firstOrNull { it is ArcItem.Settings }
    val hideItem = items.firstOrNull { it is ArcItem.Hide }
    var orderCounter = 0

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Layout(
            content = {
                val c = MikaTheme.colors
                Column(
                    modifier = Modifier
                        .widthIn(min = minDockWidthDp, max = maxDockWidthDp)
                        .graphicsLayer {
                            val p = MikaMotion.Decelerate.transform(shown.value.coerceIn(0f, 1f))
                            val slidePx = 10.dp.toPx() * (1f - p)
                            translationX = if (right) slidePx else -slidePx
                            val scale = ARC_FROM_SCALE + (1f - ARC_FROM_SCALE) * p
                            scaleX = scale
                            scaleY = scale
                            alpha = (p * 1.6f).coerceAtMost(1f)
                            transformOrigin = TransformOrigin(if (right) 1f else 0f, 0.5f)
                        }
                        .glass(c, RoundedCornerShape(22.dp), need = false)
                        .pointerInput(Unit) { detectTapGestures { /* absorb taps on dock surface */ } }
                        .padding(horizontal = 10.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 360.dp)
                            .verticalScroll(androidx.compose.foundation.rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        statuses.forEach { item ->
                            val idx = orderCounter++
                            DockStatusRow(
                                item = item,
                                order = idx,
                                close = close,
                                onClick = { tap(item) },
                            )
                        }
                        slots.forEach { item ->
                            val idx = orderCounter++
                            DockSlotRow(
                                item = item,
                                order = idx,
                                close = close,
                                onClick = { tap(item) },
                                onRegion = longPick?.takeIf { item.isAskScreen() }?.let { handler ->
                                    { if (!shut) handler(item) }
                                },
                            )
                        }
                    }
                    if (settingsItem != null || hideItem != null) {
                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 2.dp),
                            color = c.ink.copy(alpha = 0.08f),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            settingsItem?.let { item ->
                                val idx = orderCounter++
                                DockFooterButton(
                                    item = item,
                                    order = idx,
                                    close = close,
                                    onClick = { tap(item) },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            hideItem?.let { item ->
                                val idx = orderCounter++
                                DockFooterButton(
                                    item = item,
                                    order = idx,
                                    close = close,
                                    onClick = { tap(item) },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
            },
            modifier = Modifier.testTag("capsule-arc")
                .semantics { isTraversalGroup = true }
                .pointerInput(Unit) { detectTapGestures { dismiss() } },
        ) { measurables, _ ->
            val maxMeasurableW = (frame.reach - pad * 2).coerceAtLeast((180 * density).toInt())
            val dock = measurables.first().measure(Constraints(maxWidth = maxMeasurableW))
            val dockWidth = dock.width
            val dockHeight = dock.height
            val width = maxOf(dockWidth + pad * 2, frame.cover.x)
            val spanTop = minOf(frame.spots.minOf { it.y } - dockHeight / 2, frame.from.y - dockHeight / 2)
            val maxBottom = maxOf(frame.spots.maxOf { it.y } + pad, frame.cover.y, dockHeight + pad * 2)
            val height = maxOf(dockHeight + pad * 2, frame.cover.y, maxBottom)
            val y = (frame.from.y - dockHeight / 2).coerceIn(pad, (height - dockHeight - pad).coerceAtLeast(pad))
            val x = if (right) width - dockWidth - pad else pad
            val _unusedTop = spanTop
            layout(width, height) {
                dock.place(x, y)
            }
        }
    }
}

@Composable
private fun DockStatusRow(
    item: ArcItem,
    order: Int,
    close: CustomAccessibilityAction,
    onClick: () -> Unit,
) {
    val c = MikaTheme.colors
    val text = arcLabel(item)
    val tone = ArcTone.of(item)
    val bg = if (tone == ArcTone.Done) c.okSoft else c.accentSoft
    val fg = if (tone == ArcTone.Done) c.ok else c.accent
    val click = rememberUpdatedState(onClick)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(bg)
            .clickable { click.value() }
            .clearAndSetSemantics {
                contentDescription = text
                role = Role.Button
                onClick { click.value(); true }
                customActions = listOf(close)
                traversalIndex = order.toFloat()
            }
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            Modifier.size(30.dp).clip(CircleShape).background(fg.copy(alpha = 0.14f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(arcIcon(item), null, Modifier.size(17.dp), tint = fg)
        }
        Text(
            text = text,
            style = ArcText,
            color = fg,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun DockSlotRow(
    item: ArcItem.Slot,
    order: Int,
    close: CustomAccessibilityAction,
    onClick: () -> Unit,
    onRegion: (() -> Unit)?,
) {
    val c = MikaTheme.colors
    val text = arcLabel(item)
    val primary = item.slot.entry == LaunchEntry.AskScreen
    val iconBg = if (primary) c.accent else c.fill
    val iconFg = if (primary) c.onAccent else c.ink
    val rowBg = if (primary) c.accentSoft.copy(alpha = 0.72f) else c.fill.copy(alpha = 0.45f)
    val click = rememberUpdatedState(onClick)
    val longClick = rememberUpdatedState(onRegion)
    val view = LocalView.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(rowBg)
            .clearAndSetSemantics {
                contentDescription = text
                role = Role.Button
                onClick { click.value(); true }
                if (onRegion != null) onLongClick(label = RegionCopy.action) { longClick.value?.invoke(); true }
                customActions = listOf(close)
                traversalIndex = order.toFloat()
            }
            .then(
                if (onRegion != null) Modifier.pressOrHold(view, onClick = { click.value() }, onLongPress = { longClick.value?.invoke() })
                else Modifier.clickable(remember { MutableInteractionSource() }, indication = null, onClick = { click.value() })
            )
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            Modifier.size(32.dp).clip(CircleShape).background(iconBg),
            contentAlignment = Alignment.Center,
        ) {
            Icon(arcIcon(item), null, Modifier.size(18.dp), tint = iconFg)
        }
        Text(
            text = text,
            style = ArcText,
            color = c.ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun DockFooterButton(
    item: ArcItem,
    order: Int,
    close: CustomAccessibilityAction,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = MikaTheme.colors
    val text = arcLabel(item)
    val click = rememberUpdatedState(onClick)
    Row(
        modifier = modifier
            .clip(MikaShapes.Pill)
            .background(c.fill.copy(alpha = 0.55f))
            .clickable { click.value() }
            .clearAndSetSemantics {
                contentDescription = text
                role = Role.Button
                onClick { click.value(); true }
                customActions = listOf(close)
                traversalIndex = order.toFloat()
            }
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
    ) {
        Icon(arcIcon(item), null, Modifier.size(15.dp), tint = c.ink2)
        Text(
            text = text,
            style = ArcFooterText,
            color = c.ink2,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 按钮的底色:「问这一屏」最突出,状态入口带主题色(办好了带绿),隐藏最淡,其余是普通的玻璃底。 */
private enum class ArcTone {
    Primary, Status, Done, Plain, Quiet;

    companion object {
        fun of(item: ArcItem): ArcTone = when (item) {
            is ArcItem.Status -> if (item.kind == CapsuleKind.Done) Done else Status
            is ArcItem.Result -> of(item.status)
            is ArcItem.Slot -> if (item.slot.entry == LaunchEntry.AskScreen) Primary else Plain
            ArcItem.Settings, ArcItem.Hide -> Quiet
        }
    }
}

/** 入口旁的字(读屏也读它)。 */
internal fun arcLabel(item: ArcItem): String = when (item) {
    is ArcItem.Status -> CapsuleLauncher.statusLabel(item)
    is ArcItem.Result -> CapsuleLauncher.statusLabel(item.status)
    is ArcItem.Slot -> item.label
    ArcItem.Settings -> tr(R.string.capsule_arc_settings)
    ArcItem.Hide -> tr(R.string.capsule_arc_hide)
}

private fun arcIcon(item: ArcItem): ImageVector = when (item) {
    is ArcItem.Status -> when (item.kind) {
        CapsuleKind.Done -> MikaIcons.Check
        CapsuleKind.Failed -> MikaIcons.Exclaim
        CapsuleKind.Cancelled -> MikaIcons.Stop
        CapsuleKind.KeptPage -> MikaIcons.Globe
        CapsuleKind.Notice -> MikaIcons.Bell
        else -> MikaIcons.Spark
    }
    is ArcItem.Result -> arcIcon(item.status)
    is ArcItem.Slot -> launchIcon(item.slot.entry)
    ArcItem.Settings -> MikaIcons.Gear
    ArcItem.Hide -> MikaIcons.EyeOff
}

/** 固定四格里一个入口的图标(扇形、设置页共用)。 */
internal fun launchIcon(entry: LaunchEntry): ImageVector = when (entry) {
    LaunchEntry.AskScreen -> MikaIcons.Camera
    LaunchEntry.Talk -> MikaIcons.Mic
    LaunchEntry.Type -> MikaIcons.Keyboard
    LaunchEntry.Favorites -> MikaIcons.Star
    LaunchEntry.NewChat -> MikaIcons.New
    LaunchEntry.VoiceCall -> MikaIcons.Handset
    LaunchEntry.Teach -> MikaIcons.Hand
    LaunchEntry.OpenMika -> MikaIcons.External
    LaunchEntry.Saved -> MikaIcons.Bookmark
    LaunchEntry.MiniApp -> MikaIcons.Apps
}

private val ArcText = TextStyle(fontSize = 13.5.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold)
private val ArcFooterText = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium)
/** 每个按钮长出来要多久,一个接一个隔多久,从多小长起;整圈缩回去要多久(比展开快)。 */
private const val ARC_IN_MS = 220
private const val ARC_OUT_MS = 160
private const val ARC_STAGGER_MS = 18
private const val ARC_FROM_SCALE = 0.86f

/**
 * 读屏开着时扇形一展开,读屏焦点放到最上面那个入口(读屏顺序第一个),不留在胶囊或下面的 App 上,
 * 用户不用满屏去摸刚冒出来的一圈按钮;接着左右滑就是从上到下一个个入口。读屏没开、找不到那个入口时什么都不做,返回 false。
 * [view] 是扇形窗口里的 Compose 视图(LocalView)。
 */
internal fun focusFirstArcEntry(view: View): Boolean {
    val a11y = view.context.getSystemService(AccessibilityManager::class.java) ?: return false
    if (!a11y.isEnabled || !a11y.isTouchExplorationEnabled) return false
    val first = firstArcEntry(view) ?: return false
    // Compose 给读屏的虚拟节点编号就是语义节点的编号
    return view.accessibilityNodeProvider?.performAction(first.id, AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null) == true
}

/** 扇形里读屏顺序第一个入口(按钮、[traversalIndex] 是 0 的那个);不是 Compose 视图、还没排好时为 null。 */
internal fun firstArcEntry(view: View): SemanticsNode? {
    fun find(node: SemanticsNode): SemanticsNode? {
        val c = node.config
        if (c.getOrNull(SemanticsProperties.Role) == Role.Button && c.getOrNull(SemanticsProperties.TraversalIndex) == 0f) return node
        return node.children.firstNotNullOfOrNull(::find)
    }
    return (view as? RootForTest)?.semanticsOwner?.unmergedRootSemanticsNode?.let(::find)
}
