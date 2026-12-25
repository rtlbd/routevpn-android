/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.dns

import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import androidx.annotation.StringRes
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.FragmentManager
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.textfield.TextInputLayout
import org.amnezia.awg.R
import org.amnezia.awg.databinding.DnsServerSheetBinding
import org.amnezia.awg.dns.proxy.DnsProtocol
import java.util.UUID

/**
 * Adds a DNS server of the user's own, or changes or deletes one: name, protocol and address (two
 * for plain DNS). A fragment, so half-typed fields survive a rotation. [Host] stores the result.
 * The sheet itself keeps clear of the keyboard (adjustResize in its theme).
 */
class DnsServerSheet : BottomSheetDialogFragment() {
    interface Host {
        fun server(id: String): CustomDns?
        fun save(server: CustomDns)
        fun delete(id: String)
    }

    private var _binding: DnsServerSheetBinding? = null
    private val binding get() = checkNotNull(_binding)
    private val host get() = requireActivity() as Host
    private val serverId: String? get() = arguments?.getString(ARG_ID)

    private val protocol: DnsProtocol
        get() = binding.dnsSheetProtocol.root.protocolOf()

    override fun getTheme(): Int = R.style.ThemeOverlay_RouteVPN_BottomSheet

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View =
        DnsServerSheetBinding.inflate(inflater, container, false).also { _binding = it }.root

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val server = serverId?.let(host::server)
        binding.dnsSheetTitle.setText(if (serverId == null) R.string.dns_add else R.string.dns_edit)
        binding.dnsSheetDelete.isVisible = serverId != null
        binding.dnsSheetProtocol.dnsChoicePlain.setText(R.string.dns_ip)
        if (savedInstanceState == null) {
            binding.dnsSheetProtocol.root.check((server?.protocol ?: DnsProtocol.DOH).button)
            binding.dnsNameInput.setText(server?.name)
            binding.dnsPrimaryInput.setText(server?.addresses?.getOrNull(0))
            binding.dnsSecondaryInput.setText(server?.addresses?.getOrNull(1))
        } else {
            binding.dnsSheetProtocol.root.check(savedInstanceState.getInt(KEY_PROTOCOL))
        }

        setUpField(binding.dnsPrimaryField, required = true)
        setUpField(binding.dnsSecondaryField, required = false)
        for (input in listOf(binding.dnsPrimaryInput, binding.dnsSecondaryInput)) {
            input.setOnEditorActionListener { _, action, _ ->
                (action == EditorInfo.IME_ACTION_DONE).also { if (it) save() }
            }
        }
        binding.dnsSheetProtocol.root.addOnButtonCheckedListener { _, _, checked -> if (checked) renderProtocol() }
        binding.dnsSave.setOnClickListener { save() }
        binding.dnsSheetDelete.setOnClickListener {
            serverId?.let(host::delete)
            dismiss()
        }
        renderProtocol()
    }

    override fun onStart() {
        super.onStart()
        (dialog as? BottomSheetDialog)?.behavior?.run {
            skipCollapsed = true
            state = BottomSheetBehavior.STATE_EXPANDED
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (_binding != null) outState.putInt(KEY_PROTOCOL, protocol.button)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private fun renderProtocol() {
        val plain = protocol == DnsProtocol.PLAIN
        binding.dnsPrimaryLabel.setText(if (plain) R.string.dns_primary else R.string.dns_address)
        binding.dnsPrimaryField.placeholderText = getString(protocol.example)
        binding.dnsSecondaryLabel.isVisible = plain
        binding.dnsSecondaryField.isVisible = plain
        // Digits and dots for an IP address; names and URLs are never in Bengali letters.
        val inputType = if (plain) InputType.TYPE_CLASS_PHONE else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        if (binding.dnsPrimaryInput.inputType != inputType) binding.dnsPrimaryInput.inputType = inputType
        binding.dnsPrimaryInput.imeOptions = EditorInfo.IME_FLAG_FORCE_ASCII or
            (if (plain) EditorInfo.IME_ACTION_NEXT else EditorInfo.IME_ACTION_DONE)
        for (field in listOf(binding.dnsPrimaryField, binding.dnsSecondaryField)) setError(field, null)
        renderSave()
    }

    private fun setUpField(field: TextInputLayout, required: Boolean) {
        field.editText?.doAfterTextChanged {
            if (_binding == null) return@doAfterTextChanged
            // A complete address that can never work is named at once.
            setError(field, if (read(field) == TypedAddress.LocalNetwork) R.string.dns_error_local else null)
            renderSave()
        }
        // Red only once the user is done with the field, not while an address is half typed.
        field.editText?.setOnFocusChangeListener { _, focused ->
            if (!focused && _binding != null && text(field).isNotEmpty()) setError(field, errorOf(field, required))
        }
    }

    private fun setError(field: TextInputLayout, @StringRes error: Int?) {
        field.error = error?.let(::getString)
        field.isErrorEnabled = error != null
    }

    private fun text(field: TextInputLayout): String = field.editText?.text?.toString().orEmpty().trim()

    private fun read(field: TextInputLayout): TypedAddress = DnsAddress.read(protocol, text(field))

    @StringRes
    private fun errorOf(field: TextInputLayout, required: Boolean): Int? = when {
        text(field).isEmpty() && !required -> null
        else -> when (read(field)) {
            is TypedAddress.Ok -> null
            TypedAddress.Invalid -> protocol.error
            TypedAddress.LocalNetwork -> R.string.dns_error_local
        }
    }

    private val fields: List<Pair<TextInputLayout, Boolean>>
        get() = listOf(binding.dnsPrimaryField to true, binding.dnsSecondaryField to false)
            .filter { (_, required) -> required || protocol == DnsProtocol.PLAIN }

    private fun renderSave() {
        binding.dnsSave.isEnabled = fields.all { (field, required) -> errorOf(field, required) == null }
    }

    private fun save() {
        for ((field, required) in fields) setError(field, errorOf(field, required))
        if (fields.any { (field, _) -> field.isErrorEnabled }) return
        val addresses = fields.map { (field, _) -> read(field) }.filterIsInstance<TypedAddress.Ok>().map { it.address }.distinct()
        val name = binding.dnsNameInput.text?.toString().orEmpty().trim().ifEmpty { DnsAddress.host(protocol, addresses.first()) }
        host.save(CustomDns(serverId ?: UUID.randomUUID().toString(), name, protocol, addresses))
        dismiss()
    }

    companion object {
        private const val TAG = "dns_server"
        private const val ARG_ID = "id"
        private const val KEY_PROTOCOL = "protocol"

        /** Opens the sheet for the server [id], or to add one. */
        fun show(manager: FragmentManager, id: String?) {
            if (manager.isStateSaved || manager.findFragmentByTag(TAG) != null) return
            DnsServerSheet().apply { arguments = bundleOf(ARG_ID to id) }.show(manager, TAG)
        }
    }
}

@get:StringRes
private val DnsProtocol.example: Int
    get() = when (this) {
        DnsProtocol.PLAIN -> R.string.dns_example_ip
        DnsProtocol.DOT -> R.string.dns_example_dot
        DnsProtocol.DOH -> R.string.dns_example_doh
    }

@get:StringRes
private val DnsProtocol.error: Int
    get() = when (this) {
        DnsProtocol.PLAIN -> R.string.dns_error_invalid
        DnsProtocol.DOT -> R.string.dns_error_dot
        DnsProtocol.DOH -> R.string.dns_error_doh
    }
