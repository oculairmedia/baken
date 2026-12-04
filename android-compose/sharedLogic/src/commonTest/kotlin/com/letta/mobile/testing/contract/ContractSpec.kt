package com.letta.mobile.testing.contract

import io.kotest.core.spec.style.FunSpec

/**
 * One implementation put under a contract: a display [name] and how to build and release a fresh
 * instance. Every law builds its own instance, so laws never share state.
 *
 * The same subject type is reused for every implementation of the interface (the fake, the real
 * adapter, a third-party engine), which is how one set of laws guards all of them.
 */
internal class ContractSubject<T>(
    /** Shown in the test name, so a failure names the implementation that broke the law. */
    val name: String,
    /** Builds a fresh instance for one law. */
    val create: suspend () -> T,
    /** Releases the instance after the law, whether it passed or not. */
    val dispose: suspend (T) -> Unit = {},
)

/**
 * The scope a contract body is written in: [law] declares one named law that runs against a fresh
 * instance of the [ContractSubject].
 */
internal class ContractScope<T>(
    private val spec: FunSpec,
    private val subject: ContractSubject<T>,
) {
    /** Declares a law. [check] receives a fresh instance; it is disposed afterwards. */
    fun law(name: String, check: suspend T.() -> Unit) {
        spec.test("${subject.name}: $name") {
            val instance = subject.create()
            try {
                instance.check()
            } finally {
                subject.dispose(instance)
            }
        }
    }
}

/**
 * Base of every reusable Kotest contract spec.
 *
 * # How to add a contract for a new interface
 *
 * 1. Write the contract as an `internal abstract class XContractSpec(subject: ContractSubject<X>) :
 *    ContractSpec<X>(subject, { ... })` next to the fakes for X, in `commonTest`. Pass the laws as the
 *    trailing lambda: a body in the constructor, not `init`, so the subject is set before the laws
 *    register (an abstract property read in `init` is still null).
 * 2. Declare each law with `law("what must hold") { ... }`. Inside, `this` is the instance under
 *    test. Use Kotest assertions (`io.kotest.matchers`) and, for laws over many inputs,
 *    `io.kotest.property.checkAll` with a small `iterations` count. A law states behaviour any
 *    implementation must show, never a detail of one implementation; anything implementation-specific
 *    (the phrases an engine accepts, the frames a codec needs) comes in through extra constructor
 *    parameters of the contract, like [ContractSubject].
 * 3. Run it against each implementation with a concrete one-line subclass:
 *    `internal class FakeXContractSpec : XContractSpec(ContractSubject("fake") { FakeX() })`. A new
 *    real adapter adds one such subclass in its own test source set and inherits every law.
 * 4. Where a contract needs several arrangements (open failure, asset states), prefer more laws over
 *    flags on the subject.
 *
 * # Where it runs
 *
 * Specs compile for every target. They run on the JVM and the Android host tests (`jvmTest`,
 * `testAndroidHostTest`), through the JUnit Platform; the existing `kotlin.test` tests run beside them
 * unchanged. wasmJs and native need the `io.kotest` Gradle plugin and KSP, which are not applied here
 * yet, so there the specs compile but do not execute.
 */
internal abstract class ContractSpec<T>(
    subject: ContractSubject<T>,
    laws: ContractScope<T>.() -> Unit,
) : FunSpec({
    // `this` is the FunSpec being built; the scope registers its laws as tests.
    ContractScope(this, subject).laws()
})
