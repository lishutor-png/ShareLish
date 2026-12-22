package com.example

import com.example.core.common.AppError
import com.example.core.common.AppResult
import com.example.domain.usecase.DeviceNameValidator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceNameValidatorTest {

    private val validator = DeviceNameValidator()

    @Test
    fun `rejects empty and whitespace-only names`() {
        assertEquals(AppResult.Error(AppError.DeviceNameEmpty), validator.validate(""))
        assertEquals(AppResult.Error(AppError.DeviceNameEmpty), validator.validate("   \t  "))
    }

    @Test
    fun `trims outer whitespace and collapses inner spaces`() {
        val result = validator.validate("   Pixel   Studio   Pro  ")
        assertEquals(AppResult.Success("Pixel Studio Pro"), result)
    }

    @Test
    fun `rejects name exceeding max length`() {
        val tooLong = "A".repeat(DeviceNameValidator.DEFAULT_MAX_LENGTH + 1)
        val result = validator.validate(tooLong)
        assertEquals(
            AppResult.Error(AppError.DeviceNameTooLong(DeviceNameValidator.DEFAULT_MAX_LENGTH)),
            result
        )
    }

    @Test
    fun `accepts name at exact max length`() {
        val maxName = "B".repeat(DeviceNameValidator.DEFAULT_MAX_LENGTH)
        val result = validator.validate(maxName)
        assertTrue(result is AppResult.Success)
        assertEquals(maxName, (result as AppResult.Success).data)
    }

    @Test
    fun `rejects control characters`() {
        val result = validator.validate("My\u0007Phone")
        assertEquals(AppResult.Error(AppError.DeviceNameInvalidCharacters), result)
    }
}
