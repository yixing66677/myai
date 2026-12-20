package com.example.myai.widget

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import androidx.core.view.GravityCompat
import androidx.drawerlayout.widget.DrawerLayout

class InterruptibleDrawerLayout @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : DrawerLayout(context, attrs, defStyleAttr) {

    private var lastSlideOffset = 0f
    private var settling = false

    init {
        addDrawerListener(object : SimpleDrawerListener() {
            override fun onDrawerSlide(drawerView: View, slideOffset: Float) {
                lastSlideOffset = slideOffset
            }
            override fun onDrawerStateChanged(newState: Int) {
                settling = newState == STATE_SETTLING
            }
        })
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN && settling) {
            val drawer = drawerForStart()
            if (drawer != null) {
                val x = ev.x.toInt()
                val y = ev.y.toInt()
                val inside = x >= drawer.left && x <= drawer.right && y >= drawer.top && y <= drawer.bottom
                if (!inside) {
                    if (lastSlideOffset > 0f) {
                        closeDrawer(GravityCompat.START)
                    } else {
                        openDrawer(GravityCompat.START)
                    }
                    return true
                }
            }
        }
        return super.onInterceptTouchEvent(ev)
    }

    private fun drawerForStart(): View? {
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            val lp = child.layoutParams as? LayoutParams ?: continue
            if ((lp.gravity and GravityCompat.START) == GravityCompat.START) return child
        }
        return null
    }
}
