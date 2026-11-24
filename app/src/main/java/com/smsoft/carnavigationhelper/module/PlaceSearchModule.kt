package com.smsoft.carnavigationhelper.module

import android.content.Context
import com.smsoft.carnavigationhelper.nav.search.CompositePlaceSearch
import com.smsoft.carnavigationhelper.nav.search.PhotonSearch
import com.smsoft.carnavigationhelper.nav.search.PlaceSearch
import com.smsoft.carnavigationhelper.nav.search.SqlitePlaceSearch
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object PlaceSearchModule {
    @Provides
    @Singleton
    fun providePlaceSearch(
        @ApplicationContext context: Context,
        preferences: UserPreferencesRepository,
    ): PlaceSearch {
        // hasData() is not suspending, so the switch is kept as a state
        val enabled = preferences.onlineSearchEnabledFlow.stateIn(
            CoroutineScope(SupervisorJob() + Dispatchers.Default), SharingStarted.Eagerly, false,
        )
        val online = PhotonSearch(
            baseUrl = { preferences.onlineSearchUrlFlow.first() },
            lang = { preferences.navLanguageFlow.first() },
        )
        val connectivity = context.getSystemService(android.net.ConnectivityManager::class.java)
        val connected = {
            val caps = connectivity?.getNetworkCapabilities(connectivity.activeNetwork)
            caps != null && caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }
        return CompositePlaceSearch(SqlitePlaceSearch(context), online, connected) { enabled.value }
    }
}
