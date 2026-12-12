/*
Copyright 2022 RethinkDNS and its authors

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
package com.celzero.bravedns.ui.bottomsheet

import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.celzero.bravedns.adapter.RethinkEndpointAdapter
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.databinding.BottomSheetRethinkListBinding
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.ui.activity.ConfigureRethinkBasicActivity
import com.celzero.bravedns.util.Themes
import com.celzero.bravedns.viewmodel.RethinkEndpointViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.get
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel

class RethinkListBottomSheet : BaseBottomSheetDialogFragment() {

    private var _binding: BottomSheetRethinkListBinding? = null

    private val b
        get() = checkNotNull(_binding)
        { "Binding accessed outside of view lifecycle" }

    private val persistentState by inject<PersistentState>()

    private var layoutManager: RecyclerView.LayoutManager? = null
    private var recyclerAdapter: RethinkEndpointAdapter? = null
    private val viewModel: RethinkEndpointViewModel by viewModel()

    private val filter: Int = 1

    override fun getTheme(): Int =
        Themes.getBottomSheetCurrentTheme(isDarkThemeOn(), persistentState.theme)

    private fun isDarkThemeOn(): Boolean {
        return resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetRethinkListBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        dialog?.window?.let { window ->
            Themes.applyBottomSheetSystemBarAppearance(window, isDarkThemeOn(), persistentState.theme)
        }
        initView()
        initClickListeners()
    }

    private fun initView() {
        layoutManager = LinearLayoutManager(requireContext())
        b.bsrRethinkListRecycler.layoutManager = layoutManager

        recyclerAdapter = RethinkEndpointAdapter(requireContext(), get())
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val globalEndpoints = get<AppConfig>().getGlobalRethinkEndpoints()
            withContext(Dispatchers.Main) {
                if (isAdded && _binding != null) {
                    recyclerAdapter?.setGlobalEndpoints(globalEndpoints)
                }
            }
        }
        viewModel.setFilter(filter)
        viewModel.rethinkEndpointList.observe(viewLifecycleOwner) {
            recyclerAdapter?.submitData(viewLifecycleOwner.lifecycle, it)
        }
        b.bsrRethinkListRecycler.adapter = recyclerAdapter
    }

    private fun initClickListeners() {
        b.bsrConfigure.setOnClickListener { openRethinkBasicActivity() }
    }

    private fun openRethinkBasicActivity() {
        val intent = Intent(requireContext(), ConfigureRethinkBasicActivity::class.java)
        intent.putExtra(
            ConfigureRethinkBasicActivity.INTENT,
            ConfigureRethinkBasicActivity.FragmentLoader.REMOTE.ordinal
        )
        startActivity(intent)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
