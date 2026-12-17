package io.legado.app.model.jsSource

import androidx.collection.LruCache
import com.script.CompiledScript
import com.script.ScriptBindings
import com.script.buildScriptBindings
import com.script.rhino.RhinoScriptEngine
import io.legado.app.data.entities.BaseSource
import io.legado.app.data.entities.BookSource
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.CacheManager
import io.legado.app.help.JsExtensions
import io.legado.app.help.http.CookieStore
import io.legado.app.help.http.dns.DnsScope
import io.legado.app.model.SharedJsScope
import io.legado.app.utils.GSON
import org.htmlunit.corejs.javascript.Scriptable
import org.htmlunit.corejs.javascript.ScriptableObject
import org.htmlunit.corejs.javascript.Undefined
import org.htmlunit.corejs.javascript.Wrapper
import org.htmlunit.corejs.javascript.Function as JsFunction
import kotlin.coroutines.CoroutineContext

/**
 * 纯JS单文件源执行器。
 *
 * 每次调用新建 scope（并发隔离）：绑定 java/source/baseUrl/cookie/cache 与本次参数，
 * 书源带 jsLib 时挂它已有的共享作用域，否则新建运行时作用域；先 eval 主脚本，
 * 再 eval 调用表达式。只走 eval 通道。
 */
class JsSourceEngine(
    private val source: BookSource,
    private val coroutineContext: CoroutineContext? = null,
) : JsExtensions {

    override fun getSource(): BaseSource = source

    override fun getTag(): String = source.getTag()

    /** 调用顶层函数并归一化返回值；函数缺失抛出明确错误 */
    fun callFunction(name: String, args: List<Pair<String, Any?>>): String? {
        val scope = buildScope(args)
        if (ScriptableObject.getProperty(scope, name) !is JsFunction) {
            throw NoStackTraceException("JS源缺少函数 $name")
        }
        val callExpr = "$name(${args.joinToString(", ") { it.first }})"
        return normalizeJsResult(compile(callExpr).eval(scope, coroutineContext))
    }

    /** 调用可选顶层函数：缺失返回 null */
    fun callFunctionIfExists(name: String, args: List<Pair<String, Any?>>): String? {
        val scope = buildScope(args)
        if (ScriptableObject.getProperty(scope, name) !is JsFunction) {
            return null
        }
        val callExpr = "$name(${args.joinToString(", ") { it.first }})"
        return normalizeJsResult(compile(callExpr).eval(scope, coroutineContext))
    }

    private fun buildScope(args: List<Pair<String, Any?>>): Scriptable {
        val mainJs = source.mainJs
        if (mainJs.isNullOrBlank()) throw NoStackTraceException("mainJs 为空，不是 JS 源")
        val bindings = buildScriptBindings { b ->
            b["java"] = this
            b["source"] = source
            b["sourceApi"] = source
            b["baseUrl"] = source.getKey()
            b["cookie"] = CookieStore
            b["cache"] = CacheManager
            args.forEach { (k, v) -> b[k] = v }
        }
        val scope = sharedScope(bindings)
        compile(mainJs).eval(scope, coroutineContext)
        return scope
    }

    /** 有 jsLib 就复用它的共享作用域，没有就新建运行时作用域 */
    private fun sharedScope(bindings: ScriptBindings): Scriptable {
        val libScope = if (source.jsLib.isNullOrBlank()) {
            null
        } else {
            SharedJsScope.getScope(source.jsLib, coroutineContext, DnsScope.READING)
        }
        return libScope ?: RhinoScriptEngine.getRuntimeScope(bindings)
    }

    companion object {

        /**
         * 主脚本与调用表达式共用的编译缓存。挂在 companion 上被所有实例和线程共享，
         * 用自带锁的 androidx LruCache，不用裸 HashMap。
         */
        private val scriptCache = LruCache<String, CompiledScript>(64)

        private fun compile(js: String): CompiledScript {
            scriptCache[js]?.let { return it }
            return RhinoScriptEngine.compile(js).also { scriptCache.put(js, it) }
        }

        /** JS 返回值归一化：String 原样；null/Undefined 为 null；其余交给 GSON */
        fun normalizeJsResult(result: Any?): String? {
            var value = result
            if (value is Wrapper) value = value.unwrap()
            return when {
                value == null || value is Undefined -> null
                value is String -> value
                value is CharSequence -> value.toString()
                else -> GSON.toJson(value)
            }
        }
    }
}
