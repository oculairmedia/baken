package com.letta.mobile.platform.push

import android.content.Context
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent

typealias PhoneBackgroundDelivery = com.letta.mobile.data.push.policy.PhoneBackgroundDelivery

@EntryPoint
@InstallIn(SingletonComponent::class)
interface BackgroundDeliveryEntryPoint {
    fun backgroundDelivery(): PhoneBackgroundDelivery
}

/** Resolves background delivery from the app component, including in receivers and workers. */
fun Context.backgroundPushController(): PhoneBackgroundDelivery =
    EntryPointAccessors.fromApplication(applicationContext, BackgroundDeliveryEntryPoint::class.java).backgroundDelivery()
