
package eu.kanade.tachiyomi.network

import android.content.Context
import io.legado.app.quickjs.QuickJsSandboxBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.json.JSONTokener

@Suppress("UNCHECKED_CAST")
class JavaScriptEngine(context: Context) {
    private val bridge = QuickJsSandboxBridge(context.applicationContext ?: context)

    suspend fun <T> evaluate(script: String): T = withContext(Dispatchers.Default) {
        val wrapped = "(function(){var value=(0,eval)(${JSONObject.quote(script)});" +
            "return JSON.stringify(value === undefined ? null : value);})()"
        val encoded = bridge.evalString(wrapped)
        val value = JSONTokener(encoded).nextValue().let { parsed ->
            if (parsed == JSONObject.NULL) null else parsed
        }
        value as T
    }
}
