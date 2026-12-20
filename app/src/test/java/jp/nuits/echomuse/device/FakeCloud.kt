package jp.nuits.echomuse.device

import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/** Answers HTTP requests without a network. [onGet] runs while a GET is in flight. */
internal class FakeCloud(getBody: String, postBody: String, onGet: () -> Unit) {
    val methods = mutableListOf<String>()
    val client: OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(Interceptor { chain ->
            val req = chain.request()
            methods += req.method
            if (req.method == "GET") onGet()
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body((if (req.method == "GET") getBody else postBody).toResponseBody(null)).build()
        })
        .build()
}
