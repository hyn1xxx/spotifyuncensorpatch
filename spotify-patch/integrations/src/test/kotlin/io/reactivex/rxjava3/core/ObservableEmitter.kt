package io.reactivex.rxjava3.core

interface ObservableEmitter {
    fun onNext(value: Any)
    fun onError(error: Throwable)
    fun onComplete()
}
