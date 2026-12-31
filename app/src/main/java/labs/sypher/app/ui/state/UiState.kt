package labs.sypher.app.ui.state

sealed interface AsyncState<out T> {
    data object Loading : AsyncState<Nothing>
    data class Ready<T>(val data: T) : AsyncState<T>
    data class Error(val message: String) : AsyncState<Nothing>
}
