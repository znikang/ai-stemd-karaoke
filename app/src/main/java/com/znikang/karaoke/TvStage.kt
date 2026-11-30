package com.znikang.karaoke

import android.app.Presentation
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.util.Log
import android.view.Display
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner

/**
 * 接電視: a TV or monitor on HDMI / USB-C (or a wireless display that Android
 * offers as a second screen) shows only the stage — background and
 * subtitles — and the phone becomes the remote.
 */

/** The external display to put the stage on, or null; follows plugging in and out. */
@Composable
fun rememberTvDisplay(): Display? {
    val context = LocalContext.current
    val dm = remember { context.getSystemService(DisplayManager::class.java) }
    val tv = remember { mutableStateOf(firstTv(dm)) }
    DisposableEffect(dm) {
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(id: Int) { tv.value = firstTv(dm) }
            override fun onDisplayRemoved(id: Int) { tv.value = firstTv(dm) }
            override fun onDisplayChanged(id: Int) { tv.value = firstTv(dm) }
        }
        dm.registerDisplayListener(listener, null)
        onDispose { dm.unregisterDisplayListener(listener) }
    }
    return tv.value
}

private fun firstTv(dm: DisplayManager): Display? =
    dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).firstOrNull { it.state != Display.STATE_OFF }

/** Shows the stage on [display] while this is in the composition. */
@Composable
fun TvPresentation(display: Display, vm: KaraokeViewModel) {
    val activity = LocalContext.current as? ComponentActivity ?: return
    DisposableEffect(display.displayId) {
        val p = StagePresentation(activity, display) { TvScreen(vm) }
        try {
            p.show()
        } catch (e: RuntimeException) {  // the display went away meanwhile
            Log.w("Karaoke", "presentation not shown", e)
        }
        onDispose { p.dismiss() }
    }
}

/** What the TV shows: the stage, full screen. */
@Composable
private fun TvScreen(vm: KaraokeViewModel) {
    val s by vm.state.collectAsStateWithLifecycle()
    val subtitle by vm.subtitle.collectAsStateWithLifecycle()
    CompositionLocalProvider(LocalSubtitle provides subtitle) {
        Stage(s, Modifier.fillMaxSize())
    }
}

/** On the phone where the stage was: the stage is on the TV. */
@Composable
fun TvBanner(display: Display, s: KaraokeState, modifier: Modifier = Modifier) {
    Box(modifier.background(Panel), contentAlignment = Alignment.Center) {
        Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text("📺 畫面在電視上", color = TextMain, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Text(display.name ?: "外接螢幕", color = TextDim, fontSize = 13.sp)
            if (s.playing) {
                Text("唱的時候手機螢幕會保持亮著（關螢幕電視畫面會停）", color = TextDim, fontSize = 12.sp, textAlign = TextAlign.Center)
            }
        }
    }
}

/** A Presentation (a window on the other display) holding Compose content. */
private class StagePresentation(
    private val activity: ComponentActivity,
    display: Display,
    private val content: @androidx.compose.runtime.Composable () -> Unit,
) : Presentation(activity as Context, display) {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window?.decorView?.let {
            it.setViewTreeLifecycleOwner(activity)
            it.setViewTreeSavedStateRegistryOwner(activity)
            it.setViewTreeViewModelStoreOwner(activity)
        }
        setContentView(ComposeView(context).apply { setContent(content) })
    }
}
