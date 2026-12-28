package com.aiyougame.companion.data.network

import com.aiyougame.companion.BuildConfig
import com.aiyougame.companion.data.api.AiyougameApi
import com.aiyougame.companion.data.interceptor.AuthInterceptor
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.TimeUnit
import javax.inject.Named
import javax.inject.Singleton

/**
 * Hilt module providing singleton instances of the network stack.
 * Uses the emulator host by default, or loopback through adb reverse.
 */
@Module
@InstallIn(SingletonComponent::class)
object NetworkModule {

    @Provides
    @Singleton
    fun provideOkHttpClient(authInterceptor: AuthInterceptor): OkHttpClient {
        return OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .addInterceptor(authInterceptor)
            .addInterceptor { chain ->
                val request = chain.request().newBuilder()
                    .header("Content-Type", "application/json")
                    .build()
                chain.proceed(request)
            }
            .build()
    }

    @Provides
    @Singleton
    fun provideRetrofit(okHttpClient: OkHttpClient): Retrofit {
        return Retrofit.Builder()
            .baseUrl(BuildConfig.API_BASE_URL)
            .client(okHttpClient)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
    }

    @Provides
    @Singleton
    fun provideAiyougameApi(retrofit: Retrofit): AiyougameApi {
        return retrofit.create(AiyougameApi::class.java)
    }

    /**
     * Bare OkHttpClient for model CDN downloads.
     * No auth interceptor — CDN URLs are public and Range-header-aware.
     * Uses a separate dispatcher from the auth client to avoid thread contention.
     */
    @Provides
    @Singleton
    @Named("download")
    fun provideDownloadOkHttpClient(): OkHttpClient {
        return OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)   // large GGUF may take minutes
            .writeTimeout(30, TimeUnit.SECONDS)
            .dispatcher(okhttp3.Dispatcher().apply {
                maxRequests = 1  // one model at a time
            })
            .build()
    }

    /**
     * OkHttpClient for Ollama HTTP API.
     * Longer read timeout for model inference (streaming can be slow).
     * No auth — Ollama runs on localhost/LAN without auth by default.
     */
    @Provides
    @Singleton
    @Named("ollama")
    fun provideOllamaOkHttpClient(): OkHttpClient {
        return OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(300, TimeUnit.SECONDS)   // inference may take a while
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}
