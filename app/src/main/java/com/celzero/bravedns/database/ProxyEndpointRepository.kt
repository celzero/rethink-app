/*
Copyright 2020 RethinkDNS and its authors

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

https://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
*/

package com.celzero.bravedns.database

import androidx.lifecycle.LiveData

class ProxyEndpointRepository(private val proxyEndpointDAO: ProxyEndpointDAO) {

    suspend fun update(proxyEndpoint: ProxyEndpoint) {
        proxyEndpointDAO.update(proxyEndpoint)
    }

    suspend fun insert(proxyEndpoint: ProxyEndpoint) {
        proxyEndpointDAO.insert(proxyEndpoint)
    }

    suspend fun insertAndReturnId(proxyEndpoint: ProxyEndpoint): Long {
        return proxyEndpointDAO.insertAndReturnId(proxyEndpoint)
    }

    suspend fun delete(proxyEndpoint: ProxyEndpoint) {
        proxyEndpointDAO.delete(proxyEndpoint)
    }

    suspend fun deleteById(id: Int) {
        proxyEndpointDAO.deleteById(id)
    }

    suspend fun getById(id: Int): ProxyEndpoint? {
        return proxyEndpointDAO.getById(id)
    }

    fun getEndpointsByModeLiveData(mode: Int): LiveData<List<ProxyEndpoint>> {
        return proxyEndpointDAO.getEndpointsByModeLiveData(mode)
    }

    suspend fun getEndpointsByMode(mode: Int): List<ProxyEndpoint> {
        return proxyEndpointDAO.getEndpointsByMode(mode)
    }

    suspend fun clearSelectionForMode(mode: Int) {
        proxyEndpointDAO.clearSelectionForMode(mode)
    }

    suspend fun selectEndpoint(id: Int, mode: Int) {
        proxyEndpointDAO.selectEndpoint(id, mode)
    }

    suspend fun removeConnectionStatus() {
        proxyEndpointDAO.removeConnectionStatus()
    }

    suspend fun getCount(): Int {
        return proxyEndpointDAO.getCount()
    }

    suspend fun getConnectedSocks5Proxy(): ProxyEndpoint? {
        return proxyEndpointDAO.getConnectedSocks5Proxy()
    }

    suspend fun getCustomSocks5Endpoint(): ProxyEndpoint? {
        return proxyEndpointDAO.getCustomSocks5Endpoint()
    }

    suspend fun getHttpProxyDetails(): ProxyEndpoint? {
        return proxyEndpointDAO.getHttpProxyDetails()
    }

    suspend fun getOrbotSocks5Endpoint(): ProxyEndpoint? {
        return proxyEndpointDAO.getOrbotSocks5Endpoint()
    }

    suspend fun getOrbotHttpEndpoint(): ProxyEndpoint? {
        return proxyEndpointDAO.getOrbotHttpEndpoint()
    }

    suspend fun getConnectedHttpProxy(): ProxyEndpoint? {
        return proxyEndpointDAO.getConnectedHttpProxy()
    }

    fun getConnectedProxyLiveData(): LiveData<ProxyEndpoint?> {
        return proxyEndpointDAO.getConnectedProxyLiveData()
    }

    suspend fun getConnectedOrbotProxy(): ProxyEndpoint? {
        return proxyEndpointDAO.getConnectedOrbotProxy()
    }
}
