package com.polar.androidcommunications.http.client

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

class RetrofitClient {
    companion object {
        private const val DEFAULT_FIRMWARE_UPDATE_BASE_URL = "https://firmware-management.polar.com/"

        fun createRetrofitInstance(): Retrofit = createRetrofitInstance(DEFAULT_FIRMWARE_UPDATE_BASE_URL.toHttpUrl())

        internal fun createRetrofitInstance(baseUrl: HttpUrl): Retrofit {
            return Retrofit.Builder()
                .baseUrl(baseUrl)
                .addConverterFactory(GsonConverterFactory.create())
                .build()
        }
    }
}

object HttpResponseCodes {
    const val OK = 200
    const val NO_CONTENT = 204
    const val BAD_REQUEST = 400
}