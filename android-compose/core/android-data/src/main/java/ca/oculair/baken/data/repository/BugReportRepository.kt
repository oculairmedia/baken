package ca.oculair.baken.data.repository

import ca.oculair.baken.data.local.RoomBugReportLocalStore
import javax.inject.Inject
import javax.inject.Singleton

/** Android binding for [CachedBugReportRepository]. Phase 5o. */
@Singleton
class BugReportRepository @Inject constructor(
    localStore: RoomBugReportLocalStore,
) : CachedBugReportRepository(
    localStore = localStore,
)
