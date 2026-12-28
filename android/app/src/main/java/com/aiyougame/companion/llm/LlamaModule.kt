package com.aiyougame.companion.llm

import android.content.Context
import com.aiyougame.companion.BuildConfig
import com.aiyougame.companion.engine.ChatTemplateLoader
import com.aiyougame.companion.engine.ChatTemplateLoaderImpl
import com.aiyougame.companion.engine.ModelDownloader
import com.aiyougame.companion.engine.ModelDownloaderImpl
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import okhttp3.OkHttpClient
import javax.inject.Named
import javax.inject.Provider
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object LlamaModule {

    // Each provider call must return a fresh engine. Only the network client,
    // asset loaders and downloads can be shared across character lifecycles.
    @Provides
    fun provideEngine(
        native: Provider<LlamaEngineImpl>,
        ollama: Provider<OllamaEngineImpl>,
    ): LlamaEngine = if (BuildConfig.OLLAMA_ENABLED) ollama.get() else native.get()

    @Provides
    @Singleton
    fun provideChatTemplateLoader(
        @ApplicationContext context: Context,
    ): ChatTemplateLoader = ChatTemplateLoaderImpl(context)

    @Provides
    @Singleton
    fun provideModelDownloader(
        @ApplicationContext context: Context,
        @Named("download") okHttpClient: OkHttpClient,
    ): ModelDownloader = ModelDownloaderImpl(context, okHttpClient)
}
