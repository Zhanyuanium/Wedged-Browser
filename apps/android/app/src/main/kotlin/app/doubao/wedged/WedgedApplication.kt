package app.doubao.wedged

import android.app.Application
import app.doubao.wedged.core.PlatformServices
import app.doubao.wedged.ffi.EngineCoreService
import app.doubao.wedged.ffi.StubEngineClient

class WedgedApplication : Application() {
    // One graph per process. Native open and the initial refresh will run after first draw.
    val services: PlatformServices by lazy {
        PlatformServices(
            core = EngineCoreService(StubEngineClient(), StubEngineClient.emptyView),
        )
    }
}
