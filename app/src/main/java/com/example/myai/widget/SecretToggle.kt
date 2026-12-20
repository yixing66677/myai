package com.example.myai.widget

import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.MotionEvent
import android.widget.EditText
import com.example.myai.R

/**
 * 密钥框尾部小眼睛：点一下明文/密文互切（睁眼=显示、闭眼=隐藏）。
 * 判定方式与「模型与设置」里那几个密钥框一致：只认右端 drawableEnd 那一下，其余触摸照常交给输入框。
 */
object SecretToggle {

    fun attach(et: EditText) {
        et.setOnTouchListener { v, e ->
            val tv = v as EditText
            val dr = tv.compoundDrawables[2] ?: return@setOnTouchListener false
            if (e.x < tv.width - tv.paddingRight - dr.bounds.width()) return@setOnTouchListener false
            if (e.action == MotionEvent.ACTION_UP) {
                val hidden = tv.transformationMethod is PasswordTransformationMethod
                tv.inputType = if (hidden)
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                else
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                tv.setCompoundDrawablesRelativeWithIntrinsicBounds(
                    0, 0, if (hidden) R.drawable.ic_eye_open else R.drawable.ic_eye_closed, 0)
                tv.setSelection(tv.text?.length ?: 0)
                tv.performClick()
            }
            true
        }
    }
}
