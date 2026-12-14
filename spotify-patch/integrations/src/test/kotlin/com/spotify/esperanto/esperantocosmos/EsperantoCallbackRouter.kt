package com.spotify.esperanto.esperantocosmos

import com.spotify.cosmos.cosmos.Lifetime
import com.spotify.cosmos.cosmos.Request
import com.spotify.cosmos.cosmos.ResolveCallback

interface EsperantoCallbackRouter {
    fun resolve(request: Request, callback: ResolveCallback): Lifetime
}
