package chat.convert.shared.validation

object Validation {
    private val emailRegex = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")
    private val usernameRegex = Regex("^[A-Za-z0-9_.-]{3,32}$")

    fun email(value: String): String? = when {
        value.isBlank() -> "Введите email"
        value.length > 254 || !emailRegex.matches(value.trim()) -> "Некорректный email"
        else -> null
    }

    fun username(value: String): String? = when {
        value.isBlank() -> "Введите имя пользователя"
        !usernameRegex.matches(value.trim()) -> "3–32 символа: латиница, цифры, _ . -"
        else -> null
    }

    fun password(value: String): String? = when {
        value.length < 8 -> "Пароль должен содержать минимум 8 символов"
        value.length > 128 -> "Пароль слишком длинный"
        value.isBlank() -> "Введите пароль"
        else -> null
    }

    fun message(value: String, hasAttachments: Boolean = false): String? = when {
        value.length > 8000 -> "Сообщение слишком длинное"
        value.isBlank() && !hasAttachments -> "Введите сообщение"
        else -> null
    }

    fun groupName(value: String): String? = when {
        value.isBlank() -> "Введите название группы"
        value.length > 100 -> "Название не должно превышать 100 символов"
        else -> null
    }
}
