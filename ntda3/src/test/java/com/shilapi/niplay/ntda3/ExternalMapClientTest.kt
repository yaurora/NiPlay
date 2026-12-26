package com.shilapi.niplay.ntda3

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Parcel
import android.os.RemoteException
import android.view.Surface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.eq
import org.mockito.ArgumentMatchers.nullable
import org.mockito.Mockito.any
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ExternalMapClientTest {
    private lateinit var activity: Activity
    private val connections = mutableListOf<ServiceConnection>()
    private val firstFrames = mutableListOf<Pair<SurfaceTexture, Long>>()
    private val visibility = mutableListOf<Boolean>()

    @Before
    fun setUp() {
        activity = mock(Activity::class.java)
        val packageManager = mock(PackageManager::class.java)
        `when`(activity.packageManager).thenReturn(packageManager)
        `when`(packageManager.queryIntentServices(any(Intent::class.java), eq(0)))
            .thenReturn(listOf(ResolveInfo()))
        `when`(activity.bindService(
            any(Intent::class.java),
            any(ServiceConnection::class.java),
            eq(Context.BIND_AUTO_CREATE),
        )).thenAnswer {
            connections += it.getArgument<ServiceConnection>(1)
            true
        }
    }

    @Test
    fun errorRebindsAndIgnoresCallbacksFromTheOldGeneration() {
        val client = client()
        val oldHost = Host(client)
        client.start()
        oldHost.connect(connections.single())
        oldHost.reply(ExternalMapClient.MSG_ERROR)

        assertEquals(2, connections.size)
        verify(activity).unbindService(connections[0])

        oldHost.reply(ExternalMapClient.MSG_ATTACHED)
        oldHost.reply(ExternalMapClient.MSG_FRAME)
        connections[0].onServiceDisconnected(COMPONENT)
        assertEquals(2, connections.size)
        assertTrue(firstFrames.isEmpty())

        val currentHost = Host(client)
        currentHost.connect(connections[1])
        currentHost.reply(ExternalMapClient.MSG_ATTACHED)
        currentHost.reply(ExternalMapClient.MSG_FRAME)
        assertEquals(1, firstFrames.size)
        assertEquals(listOf(true), visibility)

        client.stop()
        verify(activity).unbindService(connections[1])
    }

    @Test
    fun remoteExceptionDuringAttachUnbindsAndRebinds() {
        val client = client()
        val deadBinder = mock(IBinder::class.java)
        `when`(deadBinder.transact(
            anyInt(),
            any(Parcel::class.java),
            nullable(Parcel::class.java),
            anyInt(),
        )).thenThrow(RemoteException())

        client.start()
        connections.single().onServiceConnected(COMPONENT, deadBinder)

        assertEquals(2, connections.size)
        verify(activity).unbindService(connections[0])

        val host = Host(client)
        host.connect(connections[1])
        host.reply(ExternalMapClient.MSG_ATTACHED)
        host.reply(ExternalMapClient.MSG_FRAME)
        assertEquals(1, firstFrames.size)
        client.stop()
    }

    @Test
    fun stopReleasesATextureThatWasNotHandedOff() {
        val client = client()
        client.start()
        val (texture, surface) = replaceSurfaceWithMocks(client)

        client.stop()

        verify(texture).release()
        verify(surface).release()
    }

    @Test
    fun stopKeepsAHandedOffTextureAliveAcrossReconnect() {
        val client = client()
        client.start()
        val (texture, surface) = replaceSurfaceWithMocks(client)
        val oldHost = Host(client)
        oldHost.connect(connections[0])
        oldHost.reply(ExternalMapClient.MSG_ATTACHED)
        oldHost.reply(ExternalMapClient.MSG_FRAME)
        oldHost.reply(ExternalMapClient.MSG_ERROR)

        val newHost = Host(client)
        newHost.connect(connections[1])
        newHost.reply(ExternalMapClient.MSG_ATTACHED)
        newHost.reply(ExternalMapClient.MSG_FRAME)
        assertEquals(2, firstFrames.size)
        assertSame(texture, firstFrames[0].first)
        assertSame(texture, firstFrames[1].first)

        client.stop()

        verify(texture, never()).release()
        verify(surface).release()
    }

    @Test
    fun persistentErrorsStopAfterBoundedRetries() {
        val client = client()
        client.start()
        repeat(3) { attempt ->
            val host = Host(client)
            host.connect(connections[attempt])
            host.reply(ExternalMapClient.MSG_ERROR)
        }
        val finalHost = Host(client)
        finalHost.connect(connections[3])
        finalHost.reply(ExternalMapClient.MSG_ERROR)

        assertEquals(4, connections.size)
        client.stop()
    }

    @Test
    fun unavailableMapHostDoesNotAllocateSurfaceOrConnection() {
        val packageManager = activity.packageManager
        `when`(packageManager.queryIntentServices(any(Intent::class.java), eq(0))).thenReturn(emptyList())
        val client = client()
        client.start()

        assertEquals(null, field(client, "surfaceTexture"))
        assertEquals(null, field(client, "surface"))
        assertEquals(null, field(client, "connection"))
        assertEquals(null, field(client, "replies"))
        assertTrue(connections.isEmpty())

        `when`(packageManager.queryIntentServices(any(Intent::class.java), eq(0))).thenAnswer { null }
        client.start()

        assertEquals(null, field(client, "surfaceTexture"))
        assertEquals(null, field(client, "surface"))
        assertEquals(null, field(client, "connection"))
        assertEquals(null, field(client, "replies"))
        assertTrue(connections.isEmpty())
    }

    private fun client() = ExternalMapClient(
        activity,
        visibility::add,
        { texture, latency -> firstFrames += texture to latency },
        { _, action -> action() },
    )

    private fun replaceSurfaceWithMocks(client: ExternalMapClient): Pair<SurfaceTexture, Surface> {
        (field(client, "surface") as Surface).release()
        (field(client, "surfaceTexture") as SurfaceTexture).release()
        val texture = mock(SurfaceTexture::class.java)
        val surface = mock(Surface::class.java)
        setField(client, "surfaceTexture", texture)
        setField(client, "surface", surface)
        return texture to surface
    }

    private fun field(client: ExternalMapClient, name: String): Any? =
        ExternalMapClient::class.java.getDeclaredField(name).apply { isAccessible = true }.get(client)

    private fun setField(client: ExternalMapClient, name: String, value: Any) {
        ExternalMapClient::class.java.getDeclaredField(name).apply { isAccessible = true }.set(client, value)
    }

    private class Host(private val client: ExternalMapClient) {
        val messages = mutableListOf<Message>()
        private val messenger = Messenger(Handler(Looper.getMainLooper()) { message ->
            messages += message
            true
        })
        private lateinit var replies: Messenger

        fun connect(connection: ServiceConnection) {
            connection.onServiceConnected(COMPONENT, messenger.binder)
            idle()
            replies = ExternalMapClient::class.java.getDeclaredField("replies")
                .apply { isAccessible = true }.get(client) as Messenger
        }

        fun reply(what: Int) {
            replies.send(Message.obtain(null, what).apply {
                if (what == ExternalMapClient.MSG_FRAME) {
                    data = Bundle().apply {
                        putLong(ExternalMapClient.KEY_FRAME_TIME_NANOS, System.nanoTime())
                    }
                }
            })
            idle()
        }

        private fun idle() {
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private companion object {
        val COMPONENT = ComponentName(
            ExternalMapClient.MAP_HOST_PACKAGE,
            "${ExternalMapClient.MAP_HOST_PACKAGE}.Ntda3MapService",
        )
    }
}
