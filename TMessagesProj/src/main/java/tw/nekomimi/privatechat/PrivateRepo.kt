package tw.nekomimi.privatechat

import android.content.Context
import android.os.Handler
import android.os.Looper
import tw.nekomimi.privatechat.net.PrivateApiClient
import tw.nekomimi.privatechat.net.PrivateApiException
import tw.nekomimi.privatechat.net.PrivateUser
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.Executors

/** Shared background executor, singleton API client and simple main-thread helpers. */
object PrivateRepo {
    val io = Executors.newCachedThreadPool()
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var cachedClient: PrivateApiClient? = null

    @Volatile
    var me: PrivateUser? = null
        private set

    fun client(context: Context): PrivateApiClient {
        val baseUrl = PrivateSession.baseUrl(context)
        val token = PrivateSession.token(context) ?: throw IllegalStateException(MygramStrings.pick("尚未登录", "Not signed in"))
        val current = cachedClient
        if (current != null && current.baseUrl == baseUrl && current.token == token) return current
        val created = PrivateApiClient(baseUrl, token)
        cachedClient = created
        me = PrivateSession.user(context)
        return created
    }

    fun reset() {
        MygramRealtime.stop()
        cachedClient?.disconnectEvents()
        cachedClient = null
        me = null
    }

    fun updateMe(user: PrivateUser) {
        me = user
    }

    fun ui(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else main.post(action)
    }

    fun <T> async(task: () -> T, done: (Result<T>) -> Unit) {
        io.execute {
            val result = runCatching(task)
            main.post { done(result) }
        }
    }

    fun errorText(error: Throwable): String = when (error) {
        is PrivateApiException -> when (error.status) {
            401 -> MygramStrings.pick("登录已失效，请重新登录", "Session expired. Please sign in again.")
            403 -> error.message ?: MygramStrings.pick("没有权限", "Permission denied")
            else -> error.message ?: MygramStrings.pick("请求失败 (${error.status})", "Request failed (${error.status})")
        }
        is UnknownHostException -> MygramStrings.pick("无法解析服务器地址", "Unable to resolve the server address")
        is ConnectException -> MygramStrings.pick("连接不上服务器，请检查地址和网络", "Cannot connect to the server. Check the address and network.")
        is SocketTimeoutException -> MygramStrings.pick("连接超时", "Connection timed out")
        else -> error.message ?: error.javaClass.simpleName
    }
}