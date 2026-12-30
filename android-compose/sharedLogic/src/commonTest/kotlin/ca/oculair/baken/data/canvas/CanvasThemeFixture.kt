package ca.oculair.baken.data.canvas

internal object CanvasThemeFixture {
    const val TOPIC = "canvas:new"
    val first = CanvasOp.AddElementOp("first", CanvasSession.LOCAL_USER_ACTOR_ID, 1L, "ink", """{"id":"ink"}""")
    const val MARKED = """{"bgColor":"#ffffffff","_followTheme":true,"elements":[]}"""
    const val LEGACY = """{"bgColor":"#ffffffff","elements":[]}"""
    const val OMITTED = """{"elements":[]}"""
    const val POLICY = """{"type":"set_background","opId":"policy","actorId":"a","lamport":1,"colorHex":"#ffffffff","followTheme":true}"""
}
