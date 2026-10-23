package works.resolve.key

import android.app.Application

/**
 * Application-level manual composition root: the harness transport, session
 * storage, and view models are process-wide singletons owned here as lazy
 * properties (no DI framework). Placeholder until later waves add the graph.
 */
class KeyApplication : Application()
