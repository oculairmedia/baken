package ca.oculair.baken.architecture.fixtures.clean.repository

import ca.oculair.baken.architecture.fixtures.clean.model.CleanModel

class CleanRepository {
    fun load(): CleanModel = CleanModel("clean")
}
