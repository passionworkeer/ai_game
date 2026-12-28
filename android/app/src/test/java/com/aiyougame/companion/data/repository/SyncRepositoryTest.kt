package com.aiyougame.companion.data.repository

import com.aiyougame.companion.data.api.AiyougameApi
import com.aiyougame.companion.data.model.*
import com.aiyougame.companion.data.prefs.TokenManager
import io.mockk.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * TDD RED: SyncRepository tests — define the contract for profile sync.
 */
class SyncRepositoryTest {

    private lateinit var mockApi: AiyougameApi
    private lateinit var mockTokenManager: TokenManager

    private lateinit var repository: SyncRepository

    @Before
    fun setup() {
        mockApi = mockk()
        mockTokenManager = mockk()
        repository = SyncRepository(mockApi, mockTokenManager)
    }

    @Test
    fun `getProfile returns success when logged in`() = runTest {
        val userId = "user-123"
        val expectedResponse = SyncProfileResponse(
            nickname = "Alice",
            profileJson = ProfileJson(
                likes = listOf("music", "gaming"),
                dislikes = listOf("spicy food"),
                currentMood = "happy",
                importantDates = mapOf("anniversary" to "2026-02-14")
            ),
            keyEvents = listOf(
                KeyEventDto("First date", 1710000000000L, "story"),
                KeyEventDto("Confession", 1710100000000L, "story")
            ),
            updatedAt = 1710100000000L
        )

        every { mockTokenManager.getUserId() } returns userId
        coEvery { mockApi.getSyncProfile(userId) } returns ApiResponse(
            success = true, data = expectedResponse, error = null
        )

        val result = repository.getProfile()

        assertTrue(result.isSuccess)
        assertEquals("Alice", result.getOrNull()?.nickname)
        assertEquals(2, result.getOrNull()?.keyEvents?.size)
        assertEquals("First date", result.getOrNull()?.keyEvents?.get(0)?.summary)
    }

    @Test
    fun `getProfile returns failure when not logged in`() = runTest {
        every { mockTokenManager.getUserId() } returns null

        val result = repository.getProfile()

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("Not logged in") == true)
    }

    @Test
    fun `getProfile returns failure when API returns error`() = runTest {
        every { mockTokenManager.getUserId() } returns "user-123"
        coEvery { mockApi.getSyncProfile("user-123") } returns ApiResponse(
            success = false,
            data = null,
            error = ApiError(code = "SYNC_001", message = "Profile not found")
        )

        val result = repository.getProfile()

        assertTrue(result.isFailure)
        assertEquals("Profile not found", result.exceptionOrNull()?.message)
    }

    @Test
    fun `updateProfile sends the requested fields and returns only a timestamp receipt`() = runTest {
        every { mockTokenManager.getUserId() } returns "user-123"
        val profile = ProfileJson(listOf("coding"), null, "excited", null)
        coEvery { mockApi.updateSyncProfile("user-123", any()) } returns ApiResponse(
            success = true, data = SyncProfileUpdateResponse(1234L), error = null
        )
        val result = repository.updateProfile("NewNick", profile)
        assertTrue(result.isSuccess)
        assertEquals(1234L, result.getOrThrow().updatedAt)
        coVerify { mockApi.updateSyncProfile("user-123", SyncProfileRequest("NewNick", profile)) }
    }

    @Test
    fun `Retrofit decodes the actual POST sync response without assuming GET fields`() = runTest {
        every { mockTokenManager.getUserId() } returns "fixture"
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"success":true,"data":{"updatedAt":1719840000000}}"""))
            val client = Retrofit.Builder().baseUrl(server.url("/api/v1/"))
                .addConverterFactory(GsonConverterFactory.create()).build()
                .create(AiyougameApi::class.java)
            val result = SyncRepository(client, mockTokenManager).updateProfile("NewNick", null)
            assertEquals(1719840000000L, result.getOrThrow().updatedAt)
            val request = server.takeRequest()
            assertEquals("POST", request.method)
            assertEquals("/api/v1/sync/fixture", request.path)
            assertEquals("""{"nickname":"NewNick"}""", request.body.readUtf8())
        }
    }

    @Test
    fun `updateProfile returns failure when not logged in`() = runTest {
        every { mockTokenManager.getUserId() } returns null

        val result = repository.updateProfile("NewNick", null)

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("Not logged in") == true)
    }

    @Test
    fun `updateProfile returns failure when API throws`() = runTest {
        every { mockTokenManager.getUserId() } returns "user-123"
        coEvery { mockApi.updateSyncProfile(eq("user-123"), any()) } throws RuntimeException("Server error 500")

        val result = repository.updateProfile("NewNick", null)

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("Server error") == true)
    }

    @Test
    fun `updateProfile passes null nickname and profileJson gracefully`() = runTest {
        val userId = "user-123"
        every { mockTokenManager.getUserId() } returns userId
        coEvery { mockApi.updateSyncProfile(eq(userId), any()) } returns ApiResponse(
            success = true,
            data = SyncProfileUpdateResponse(1234L),
            error = null
        )

        val result = repository.updateProfile(null, null)

        assertTrue(result.isSuccess)
    }
}
