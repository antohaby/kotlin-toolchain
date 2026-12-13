// GENERATED glue — DO NOT EDIT (koder glue generator, koder-native kgen port).
// Glue for the REAL libraries compiled into this binary (koder-native docs/ARCHITECTURE.md §5).
@file:OptIn(androidx.compose.runtime.InternalComposeApi::class)
package koder.native

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ComposeNode
import androidx.compose.runtime.Composition
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.cache
import androidx.compose.runtime.isTraceInProgress
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.traceEventEnd
import androidx.compose.runtime.traceEventStart
import androidx.compose.runtime.updateChangedFlags
import androidx.compose.runtime.internal.composableLambdaInstance
import kotlin.collections.mutableListOf
import kotlin.collections.takeLast
import kotlin.io.println
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

object GeneratedGlue {
    fun init() {
        ExtTable.regGen("kotlin.Any::()") { k, f, b, n, dst -> g_1(k, f, b, n, dst) }
        ExtTable.regGen("kotlin.collections::mutableListOf()") { k, f, b, n, dst -> g_2(k, f, b, n, dst) }
        ExtTable.regGen("kotlin.Int::plus(kotlin.Int)") { k, f, b, n, dst -> g_3(k, f, b, n, dst) }
        ExtTable.regGen("kotlin.collections.MutableList::add(E)") { k, f, b, n, dst -> g_4(k, f, b, n, dst) }
        ExtTable.regGen("kotlin.collections::takeLast(kotlin.Int)") { k, f, b, n, dst -> g_5(k, f, b, n, dst) }
        ExtTable.regGen("androidx.compose.runtime.Composer::startRestartGroup(kotlin.Int)") { k, f, b, n, dst -> g_6(k, f, b, n, dst) }
        ExtTable.regGen("kotlin.Int::and(kotlin.Int)") { k, f, b, n, dst -> g_7(k, f, b, n, dst) }
        ExtTable.regGen("kotlin.Int::or(kotlin.Int)") { k, f, b, n, dst -> g_8(k, f, b, n, dst) }
        ExtTable.regGen("androidx.compose.runtime.Composer::changedInstance(kotlin.Any?)") { k, f, b, n, dst -> g_9(k, f, b, n, dst) }
        ExtTable.regGen("androidx.compose.runtime.Composer::changed(kotlin.Int)") { k, f, b, n, dst -> g_10(k, f, b, n, dst) }
        ExtTable.regGen("androidx.compose.runtime.Composer::changed(kotlin.Any?)") { k, f, b, n, dst -> g_11(k, f, b, n, dst) }
        ExtTable.regGen("androidx.compose.runtime.Composer::shouldExecute(kotlin.Boolean,kotlin.Int)") { k, f, b, n, dst -> g_12(k, f, b, n, dst) }
        ExtTable.regGen("kotlin.Boolean::not()") { k, f, b, n, dst -> g_13(k, f, b, n, dst) }
        ExtTable.regGen("androidx.compose.runtime::isTraceInProgress()") { k, f, b, n, dst -> g_14(k, f, b, n, dst) }
        ExtTable.regGen("androidx.compose.runtime::traceEventStart(kotlin.Int,kotlin.Int,kotlin.Int,kotlin.String)") { k, f, b, n, dst -> g_15(k, f, b, n, dst) }
        ExtTable.regGen("androidx.compose.runtime::ComposeNode(kotlin.Function0<T>,kotlin.Function1<androidx.compose.runtime.Updater<T>,kotlin.Unit>,kotlin.Function2<androidx.compose.runtime.Composer,kotlin.Int,kotlin.Unit>,androidx.compose.runtime.Composer?,kotlin.Int)") { k, f, b, n, dst -> g_16(k, f, b, n, dst) }
        ExtTable.regGen("infra.Node::(kotlin.String)") { k, f, b, n, dst -> g_17(k, f, b, n, dst) }
        ExtTable.regGen("androidx.compose.runtime.Updater::set(V,kotlin.Function2<T,V,kotlin.Unit>)") { k, f, b, n, dst -> g_18(k, f, b, n, dst) }
        ExtTable.regGen("infra.Node::<set-text>(kotlin.String)") { k, f, b, n, dst -> g_19(k, f, b, n, dst) }
        ExtTable.regGen("kotlin.String::plus(kotlin.Any?)") { k, f, b, n, dst -> g_20(k, f, b, n, dst) }
        ExtTable.regGen("kotlin.Int::rem(kotlin.Int)") { k, f, b, n, dst -> g_21(k, f, b, n, dst) }
        ExtTable.regGen("androidx.compose.runtime.Composer::startReplaceGroup(kotlin.Int)") { k, f, b, n, dst -> g_22(k, f, b, n, dst) }
        ExtTable.regGen("androidx.compose.runtime::ComposeNode(kotlin.Function0<T>,kotlin.Function1<androidx.compose.runtime.Updater<T>,kotlin.Unit>,androidx.compose.runtime.Composer?,kotlin.Int)") { k, f, b, n, dst -> g_23(k, f, b, n, dst) }
        ExtTable.regGen("androidx.compose.runtime.Composer::endReplaceGroup()") { k, f, b, n, dst -> g_24(k, f, b, n, dst) }
        ExtTable.regGen("androidx.compose.runtime::traceEventEnd()") { k, f, b, n, dst -> g_25(k, f, b, n, dst) }
        ExtTable.regGen("androidx.compose.runtime.Composer::skipToGroupEnd()") { k, f, b, n, dst -> g_26(k, f, b, n, dst) }
        ExtTable.regGen("androidx.compose.runtime.Composer::endRestartGroup()") { k, f, b, n, dst -> g_27(k, f, b, n, dst) }
        ExtTable.regGen("androidx.compose.runtime.ScopeUpdateScope::updateScope(kotlin.Function2<androidx.compose.runtime.Composer,kotlin.Int,kotlin.Unit>)") { k, f, b, n, dst -> g_28(k, f, b, n, dst) }
        ExtTable.regGen("androidx.compose.runtime::updateChangedFlags(kotlin.Int)") { k, f, b, n, dst -> g_29(k, f, b, n, dst) }
        ExtTable.regGen("kotlinx.coroutines::runBlocking(kotlin.coroutines.CoroutineContext,kotlin.coroutines.SuspendFunction1<kotlinx.coroutines.CoroutineScope,T>)") { k, f, b, n, dst -> g_30(k, f, b, n, dst) }
        ExtTable.regGen("infra.TickerClock::()") { k, f, b, n, dst -> g_31(k, f, b, n, dst) }
        ExtTable.regGen("koder.runtime.HotReload::onReload(kotlin.Function1<koder.runtime.HotReload.ReloadInfo,kotlin.Unit>)") { k, f, b, n, dst -> g_32(k, f, b, n, dst) }
        ExtTable.regGenObj("koder.runtime.HotReload") { koder.runtime.HotReload }
        ExtTable.regGen("kotlin.io::println(kotlin.Any?)") { k, f, b, n, dst -> g_33(k, f, b, n, dst) }
        ExtTable.regGen("koder.runtime.HotReload.ReloadInfo::<get-functionsSwapped>()") { k, f, b, n, dst -> g_34(k, f, b, n, dst) }
        ExtTable.regGen("koder.runtime.HotReload.ReloadInfo::<get-classesReshaped>()") { k, f, b, n, dst -> g_35(k, f, b, n, dst) }
        ExtTable.regGen("koder.runtime.HotReload.ReloadInfo::<get-instancesMigrated>()") { k, f, b, n, dst -> g_36(k, f, b, n, dst) }
        ExtTable.regGen("koder.runtime.HotReload.ReloadInfo::<get-durationMs>()") { k, f, b, n, dst -> g_37(k, f, b, n, dst) }
        ExtTable.regGen("koder.runtime.HotReload::migrate(kotlin.String,kotlin.Function2<kotlin.Any?,koder.runtime.HotReload.OldShape,kotlin.Any?>)") { k, f, b, n, dst -> g_38(k, f, b, n, dst) }
        ExtTable.regGen("koder.runtime.HotReload.OldShape::<get-oldFields>()") { k, f, b, n, dst -> g_39(k, f, b, n, dst) }
        ExtTable.regGen("koder.runtime.HotReload.OldShape::<get-newFields>()") { k, f, b, n, dst -> g_40(k, f, b, n, dst) }
        ExtTable.regGen("androidx.compose.runtime::mutableStateOf(T,androidx.compose.runtime.SnapshotMutationPolicy<T>)") { k, f, b, n, dst -> g_41(k, f, b, n, dst) }
        ExtTable.regGen("androidx.compose.runtime.Recomposer::(kotlin.coroutines.CoroutineContext)") { k, f, b, n, dst -> g_42(k, f, b, n, dst) }
        ExtTable.regGen("kotlinx.coroutines.CoroutineScope::<get-coroutineContext>()") { k, f, b, n, dst -> g_43(k, f, b, n, dst) }
        ExtTable.regGen("androidx.compose.runtime::Composition(androidx.compose.runtime.Applier<*>,androidx.compose.runtime.CompositionContext)") { k, f, b, n, dst -> g_44(k, f, b, n, dst) }
        ExtTable.regGen("infra.NodeApplier::(infra.Node)") { k, f, b, n, dst -> g_45(k, f, b, n, dst) }
        ExtTable.regGen("androidx.compose.runtime.snapshots.Snapshot.Companion::registerGlobalWriteObserver(kotlin.Function1<kotlin.Any,kotlin.Unit>)") { k, f, b, n, dst -> g_46(k, f, b, n, dst) }
        ExtTable.regGenObj("androidx.compose.runtime.snapshots.Snapshot.Companion") { androidx.compose.runtime.snapshots.Snapshot.Companion }
        ExtTable.regGen("androidx.compose.runtime.snapshots.Snapshot.Companion::sendApplyNotifications()") { k, f, b, n, dst -> g_47(k, f, b, n, dst) }
        ExtTable.regGen("kotlinx.coroutines::launch(kotlin.coroutines.CoroutineContext,kotlinx.coroutines.CoroutineStart,kotlin.coroutines.SuspendFunction1<kotlinx.coroutines.CoroutineScope,kotlin.Unit>)") { k, f, b, n, dst -> g_48(k, f, b, n, dst) }
        ExtTable.regGen("androidx.compose.runtime.Recomposer::runRecomposeAndApplyChanges()") { k, f, b, n, dst -> g_49(k, f, b, n, dst) }
        ExtTable.regGen("androidx.compose.runtime.Composition::setContent(kotlin.Function2<androidx.compose.runtime.Composer,kotlin.Int,kotlin.Unit>)") { k, f, b, n, dst -> g_50(k, f, b, n, dst) }
        ExtTable.regGen("androidx.compose.runtime.internal::composableLambdaInstance(kotlin.Int,kotlin.Boolean,kotlin.Any)") { k, f, b, n, dst -> g_51(k, f, b, n, dst) }
        ExtTable.regGen("androidx.compose.runtime.MutableState::<get-value>()") { k, f, b, n, dst -> g_52(k, f, b, n, dst) }
        ExtTable.regGen("androidx.compose.runtime::LaunchedEffect(kotlin.Any?,kotlin.coroutines.SuspendFunction1<kotlinx.coroutines.CoroutineScope,kotlin.Unit>,androidx.compose.runtime.Composer?,kotlin.Int)") { k, f, b, n, dst -> g_53(k, f, b, n, dst) }
        ExtTable.regGen("androidx.compose.runtime::cache(kotlin.Boolean,kotlin.Function0<T>)") { k, f, b, n, dst -> g_54(k, f, b, n, dst) }
        ExtTable.regGen("kotlinx.coroutines::delay(kotlin.Long)") { k, f, b, n, dst -> g_55(k, f, b, n, dst) }
        ExtTable.regGen("kotlin.Int::inc()") { k, f, b, n, dst -> g_56(k, f, b, n, dst) }
        ExtTable.regGen("androidx.compose.runtime.MutableState::<set-value>(T)") { k, f, b, n, dst -> g_57(k, f, b, n, dst) }
        ExtTable.regGen("androidx.compose.runtime.Recomposer::awaitIdle()") { k, f, b, n, dst -> g_58(k, f, b, n, dst) }
        ExtTable.regGen("androidx.compose.runtime.Recomposer::cancel()") { k, f, b, n, dst -> g_59(k, f, b, n, dst) }
        ExtTable.regGen("androidx.compose.runtime.snapshots.ObserverHandle::dispose()") { k, f, b, n, dst -> g_60(k, f, b, n, dst) }
        koder.native.GlueGate.arm()
        koder.interop.SuspendLauncher.driver = { k, c, a -> glueDriverMain(k, c, a) }

    }
}

private fun g_1(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    return Any()
}

private fun g_2(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    return mutableListOf<Any?>()
}

private fun g_3(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return (f.slots[b + 0] as Int).plus((f.slots[b + 1 + 0] as Int))
}

private fun g_4(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return (f.slots[b + 0] as kotlin.collections.MutableList<Any?>).add((f.slots[b + 1 + 0] as Any?))
}

private fun g_5(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return (f.slots[b + 0] as kotlin.collections.List<*>).takeLast((f.slots[b + 1 + 0] as Int))
}

private fun g_6(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return (f.slots[b + 0] as androidx.compose.runtime.Composer).startRestartGroup((f.slots[b + 1 + 0] as Int))
}

private fun g_7(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return (f.slots[b + 0] as Int).and((f.slots[b + 1 + 0] as Int))
}

private fun g_8(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return (f.slots[b + 0] as Int).or((f.slots[b + 1 + 0] as Int))
}

private fun g_9(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return (f.slots[b + 0] as androidx.compose.runtime.Composer).changedInstance((f.slots[b + 1 + 0] as Any?))
}

private fun g_10(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return (f.slots[b + 0] as androidx.compose.runtime.Composer).changed((f.slots[b + 1 + 0] as Int))
}

private fun g_11(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return (f.slots[b + 0] as androidx.compose.runtime.Composer).changed((f.slots[b + 1 + 0] as Any?))
}

private fun g_12(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return (f.slots[b + 0] as androidx.compose.runtime.Composer).shouldExecute((f.slots[b + 1 + 0] as Boolean), (f.slots[b + 1 + 1] as Int))
}

private fun g_13(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return (f.slots[b + 0] as Boolean).not()
}

private fun g_14(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    return isTraceInProgress()
}

private fun g_15(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return traceEventStart((f.slots[b + 0] as Int), (f.slots[b + 1] as Int), (f.slots[b + 2] as Int), (f.slots[b + 3] as String))
}

private fun g_16(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    val s0 = f.slots[b + 0]
    val s1 = f.slots[b + 1]
    val s2 = f.slots[b + 2]
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    val cOuter: @Composable () -> Unit = { ComposeNode<kotlin.Any, androidx.compose.runtime.Applier<*>>(((s0 as Any) as kotlin.Function0<kotlin.Any>), ((s1 as Any) as (androidx.compose.runtime.Updater<kotlin.Any>.() -> kotlin.Unit)), ((s2 as Any) as @Composable () -> Unit)) }
    (cOuter as kotlin.Function2<androidx.compose.runtime.Composer, kotlin.Int, kotlin.Unit>).invoke((f.slots[b + 3] as androidx.compose.runtime.Composer), 1)
    return kotlin.Unit
}

private fun g_17(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return infra.Node((f.slots[b + 0] as String))
}

private fun g_18(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return (f.slots[b + 0] as androidx.compose.runtime.Updater<Any?>).set((f.slots[b + 1 + 0] as Any?), (f.slots[b + 1 + 1] as kotlin.Function2<Any?, Any?, Unit>))
}

private fun g_19(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    (f.slots[b + 0] as infra.Node).text = (f.slots[b + 1 + 0] as String)
    return kotlin.Unit
}

private fun g_20(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return (f.slots[b + 0] as String).plus((f.slots[b + 1 + 0] as Any?))
}

private fun g_21(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return (f.slots[b + 0] as Int).rem((f.slots[b + 1 + 0] as Int))
}

private fun g_22(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return (f.slots[b + 0] as androidx.compose.runtime.Composer).startReplaceGroup((f.slots[b + 1 + 0] as Int))
}

private fun g_23(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    val s0 = f.slots[b + 0]
    val s1 = f.slots[b + 1]
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    val cOuter: @Composable () -> Unit = { ComposeNode<kotlin.Any, androidx.compose.runtime.Applier<*>>(((s0 as Any) as kotlin.Function0<kotlin.Any>), ((s1 as Any) as (androidx.compose.runtime.Updater<kotlin.Any>.() -> kotlin.Unit))) }
    (cOuter as kotlin.Function2<androidx.compose.runtime.Composer, kotlin.Int, kotlin.Unit>).invoke((f.slots[b + 2] as androidx.compose.runtime.Composer), 1)
    return kotlin.Unit
}

private fun g_24(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return (f.slots[b + 0] as androidx.compose.runtime.Composer).endReplaceGroup()
}

private fun g_25(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    return traceEventEnd()
}

private fun g_26(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return (f.slots[b + 0] as androidx.compose.runtime.Composer).skipToGroupEnd()
}

private fun g_27(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return (f.slots[b + 0] as androidx.compose.runtime.Composer).endRestartGroup()
}

private fun g_28(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return (f.slots[b + 0] as androidx.compose.runtime.ScopeUpdateScope).updateScope((f.slots[b + 1 + 0] as kotlin.Function2<androidx.compose.runtime.Composer, Int, Unit>))
}

private fun g_29(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return updateChangedFlags((f.slots[b + 0] as Int))
}

private fun g_30(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    val r1 = f.slots[b + 1]
    val t1: suspend (kotlinx.coroutines.CoroutineScope) -> Any? = { b0 ->
        kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<kotlin.Any?> { c ->
            (r1 as kotlin.Function2<kotlin.Any?, kotlin.Any?, kotlin.Any?>).invoke(b0, c)
        }
    }
    return koder.native.GlueGate.without { runBlocking(((if (f.slots[b + 0] === koder.vm.KMissing || f.slots[b + 0] === null) kotlin.coroutines.EmptyCoroutineContext else f.slots[b + 0]) as kotlin.coroutines.CoroutineContext), t1) }
}

private fun g_31(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    return infra.TickerClock()
}

private fun g_32(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return (f.slots[b + 0] as koder.runtime.HotReload).onReload((f.slots[b + 1 + 0] as kotlin.Function1<koder.runtime.HotReload.ReloadInfo, Unit>))
}

private fun g_33(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return println((f.slots[b + 0] as Any?))
}

private fun g_34(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return (f.slots[b + 0] as koder.runtime.HotReload.ReloadInfo).functionsSwapped
}

private fun g_35(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return (f.slots[b + 0] as koder.runtime.HotReload.ReloadInfo).classesReshaped
}

private fun g_36(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return (f.slots[b + 0] as koder.runtime.HotReload.ReloadInfo).instancesMigrated
}

private fun g_37(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return (f.slots[b + 0] as koder.runtime.HotReload.ReloadInfo).durationMs
}

private fun g_38(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return (f.slots[b + 0] as koder.runtime.HotReload).migrate((f.slots[b + 1 + 0] as String), (f.slots[b + 1 + 1] as kotlin.Function2<Any?, koder.runtime.HotReload.OldShape, Any?>))
}

private fun g_39(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return (f.slots[b + 0] as koder.runtime.HotReload.OldShape).oldFields
}

private fun g_40(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return (f.slots[b + 0] as koder.runtime.HotReload.OldShape).newFields
}

private fun g_41(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    return mutableStateOf((f.slots[b + 0] as Any?), ((if (f.slots[b + 1] === koder.vm.KMissing || f.slots[b + 1] === null) androidx.compose.runtime.structuralEqualityPolicy<kotlin.Any?>() else f.slots[b + 1]) as androidx.compose.runtime.SnapshotMutationPolicy<Any?>))
}

private fun g_42(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return androidx.compose.runtime.Recomposer((f.slots[b + 0] as kotlin.coroutines.CoroutineContext))
}

private fun g_43(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return (f.slots[b + 0] as kotlinx.coroutines.CoroutineScope).coroutineContext
}

private fun g_44(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return Composition((f.slots[b + 0] as androidx.compose.runtime.Applier<*>), (f.slots[b + 1] as androidx.compose.runtime.CompositionContext))
}

private fun g_45(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return infra.NodeApplier((f.slots[b + 0] as infra.Node))
}

private fun g_46(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return (f.slots[b + 0] as androidx.compose.runtime.snapshots.Snapshot.Companion).registerGlobalWriteObserver((f.slots[b + 1 + 0] as kotlin.Function1<Any, Unit>))
}

private fun g_47(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return (f.slots[b + 0] as androidx.compose.runtime.snapshots.Snapshot.Companion).sendApplyNotifications()
}

private fun g_48(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    val r2 = f.slots[b + 1 + 2]
    val t2: suspend (kotlinx.coroutines.CoroutineScope) -> Unit = { b0 ->
        kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<kotlin.Any?> { c ->
            (r2 as kotlin.Function2<kotlin.Any?, kotlin.Any?, kotlin.Any?>).invoke(b0, c)
        }
    }
    return (f.slots[b + 0] as kotlinx.coroutines.CoroutineScope).launch(((if (f.slots[b + 1 + 0] === koder.vm.KMissing || f.slots[b + 1 + 0] === null) kotlin.coroutines.EmptyCoroutineContext else f.slots[b + 1 + 0]) as kotlin.coroutines.CoroutineContext), ((if (f.slots[b + 1 + 1] === koder.vm.KMissing || f.slots[b + 1 + 1] === null) kotlinx.coroutines.CoroutineStart.DEFAULT else f.slots[b + 1 + 1]) as kotlinx.coroutines.CoroutineStart), t2)
}

private val body_49: suspend (a0: androidx.compose.runtime.Recomposer) -> Unit = { a0 -> a0.runRecomposeAndApplyChanges() }

private fun g_49(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    return koder.native.ExtTable.suspendBridge(f, dst) { cont -> (body_49 as (androidx.compose.runtime.Recomposer, kotlin.coroutines.Continuation<Any?>) -> Any?)((f.slots[b + 0] as androidx.compose.runtime.Recomposer), cont) }
}

private fun g_50(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return (f.slots[b + 0] as androidx.compose.runtime.Composition).setContent(((f.slots[b + 1 + 0] as Any) as @Composable () -> Unit))
}

private fun g_51(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return composableLambdaInstance((f.slots[b + 0] as Int), (f.slots[b + 1] as Boolean), (f.slots[b + 2] as Any))
}

private fun g_52(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return (f.slots[b + 0] as androidx.compose.runtime.MutableState<Any?>).value
}

private fun g_53(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    val r1 = f.slots[b + 1]
    val t1: suspend (kotlinx.coroutines.CoroutineScope) -> Unit = { b0 ->
        kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<kotlin.Any?> { c ->
            (r1 as kotlin.Function2<kotlin.Any?, kotlin.Any?, kotlin.Any?>).invoke(b0, c)
        }
    }
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    val cOuter: @Composable () -> Unit = { LaunchedEffect((f.slots[b + 0] as Any?), t1) }
    (cOuter as kotlin.Function2<androidx.compose.runtime.Composer, kotlin.Int, kotlin.Unit>).invoke((f.slots[b + 2] as androidx.compose.runtime.Composer), 1)
    return kotlin.Unit
}

private fun g_54(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return (f.slots[b + 0] as androidx.compose.runtime.Composer).cache((f.slots[b + 1 + 0] as Boolean), (f.slots[b + 1 + 1] as kotlin.Function0<Any?>))
}

private val body_55: suspend (a0: Long) -> Unit = { a0 -> delay(a0) }

private fun g_55(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    return koder.native.ExtTable.suspendBridge(f, dst) { cont -> (body_55 as (Long, kotlin.coroutines.Continuation<Any?>) -> Any?)((f.slots[b + 0] as Long), cont) }
}

private fun g_56(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return (f.slots[b + 0] as Int).inc()
}

private fun g_57(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    (f.slots[b + 0] as androidx.compose.runtime.MutableState<Any?>).value = (f.slots[b + 1 + 0] as Any?)
    return kotlin.Unit
}

private val body_58: suspend (a0: androidx.compose.runtime.Recomposer) -> Unit = { a0 -> a0.awaitIdle() }

private fun g_58(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    return koder.native.ExtTable.suspendBridge(f, dst) { cont -> (body_58 as (androidx.compose.runtime.Recomposer, kotlin.coroutines.Continuation<Any?>) -> Any?)((f.slots[b + 0] as androidx.compose.runtime.Recomposer), cont) }
}

private fun g_59(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return (f.slots[b + 0] as androidx.compose.runtime.Recomposer).cancel()
}

private fun g_60(k: koder.vm.Koder, f: koder.vm.Frame, b: Int, n: Int, dst: Int): Any? {
    if (koder.native.ExtTable.hasMissing(f, b, n)) return koder.native.ExtTable.GlueDeclined
    return (f.slots[b + 0] as androidx.compose.runtime.snapshots.ObserverHandle).dispose()
}

/** suspend-main boot through the REAL runBlocking: the interpreted
 * main chain composes with native library coroutines. */
private fun glueDriverMain(k: koder.vm.Koder, code: koder.vm.Code, args: Array<Any?>): Any? =
    koder.native.GlueGate.without {
        runBlocking<kotlin.Any?> {
            kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<kotlin.Any?> { cont ->
                val kcont = koder.interop.KoderContinuation(k, cont)
                val slots = arrayOfNulls<kotlin.Any?>(code.slotCount + 1)
                for (i in args.indices) if (i < code.slotCount) slots[i] = args[i]
                val frame = koder.vm.Frame(code, 0, slots, null, -1, null, kcont)
                val r = k.interpreter.execute(frame)
                if (r === koder.vm.KSuspended) kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED else r
            }
        }
    }

