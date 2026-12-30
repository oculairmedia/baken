package ca.oculair.baken.data.plugin.catalog.actions


interface InstalledPluginActions<Id> {
    fun setEnabled(id: Id, on: Boolean) = Unit
    fun undo(id: Id) = Unit
    fun askRemove(id: Id?) = Unit
    fun confirmRemove() = Unit
}
