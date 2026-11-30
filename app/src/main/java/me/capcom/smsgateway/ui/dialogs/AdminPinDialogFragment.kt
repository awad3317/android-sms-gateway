package me.capcom.smsgateway.ui.dialogs

import android.app.Dialog
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.setFragmentResult
import me.capcom.smsgateway.R
import me.capcom.smsgateway.databinding.DialogAdminPinBinding
import me.capcom.smsgateway.security.AdminLockManager

class AdminPinDialogFragment : DialogFragment() {

    private var _binding: DialogAdminPinBinding? = null
    private val binding get() = _binding!!

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        _binding = DialogAdminPinBinding.inflate(layoutInflater)

        val dialog = AlertDialog.Builder(requireActivity())
            .setTitle(R.string.lock_admin_pin_title)
            .setView(binding.root)
            .setPositiveButton(R.string.confirm, null)
            .setNegativeButton(R.string.cancel, null)
            .create()

        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)

        binding.editPin.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (_binding?.inputPinLayout?.error != null) {
                    _binding?.inputPinLayout?.error = null
                }
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        dialog.setOnShowListener {
            binding.editPin.requestFocus()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                submitPin(dialog)
            }
            binding.editPin.setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    submitPin(dialog)
                    true
                } else {
                    false
                }
            }
        }

        return dialog
    }

    private fun submitPin(dialog: AlertDialog) {
        val enteredPin = binding.editPin.text?.toString().orEmpty()
        if (AdminLockManager.verifyPin(enteredPin)) {
            binding.inputPinLayout.error = null
            setFragmentResult(
                REQUEST_KEY,
                Bundle().apply {
                    putBoolean(KEY_UNLOCKED, true)
                }
            )
            dialog.dismiss()
        } else {
            binding.editPin.text?.clear()
            binding.inputPinLayout.error = getString(R.string.lock_invalid_pin)
        }
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    companion object {
        const val TAG = "AdminPinDialogFragment"
        const val REQUEST_KEY = "AdminPinDialogFragment_Result"
        private const val KEY_UNLOCKED = "unlocked"

        fun newInstance(): AdminPinDialogFragment = AdminPinDialogFragment()

        fun isUnlocked(data: Bundle): Boolean = data.getBoolean(KEY_UNLOCKED, false)
    }
}
