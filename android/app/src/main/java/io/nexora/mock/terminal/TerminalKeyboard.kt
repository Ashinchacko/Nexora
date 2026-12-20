package io.nexora.mock.terminal

import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager

/** ConnectBot 0.2 mounts its native editor inside the Compose host. Use its existing InputConnection. */
internal class TerminalKeyboard(private val host: View) {
    fun show() {
        val editor = host.terminalEditor() ?: return
        if (!editor.isFocused && !editor.requestFocus()) return
        editor.post {
            if (editor.isAttachedToWindow && editor.isFocused && editor.hasWindowFocus()) {
                editor.context.getSystemService(InputMethodManager::class.java)?.showSoftInput(editor, 0)
            }
        }
    }

    fun hide() {
        host.context.getSystemService(InputMethodManager::class.java)
            ?.hideSoftInputFromWindow(host.windowToken, 0)
    }
}

private fun View.terminalEditor(): View? {
    // The pinned library's onTerminalTap only requests Compose focus. Its internal editor
    // has no public handle and is the only matching native view within this Compose host.
    if (javaClass.name == "org.connectbot.terminal.ImeInputView" && onCheckIsTextEditor()) return this
    if (this is ViewGroup) {
        for (index in 0 until childCount) getChildAt(index).terminalEditor()?.let { return it }
    }
    return null
}
