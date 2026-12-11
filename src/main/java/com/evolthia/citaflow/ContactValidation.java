package com.evolthia.citaflow;

final class ContactValidation {
    static final String EMAIL = "(?:[^\\s@]+@[^\\s@.]+(?:\\.[^\\s@.]+)+)?";
    static final String PHONE = "(?:\\+?[0-9]{1,15})?";

    private ContactValidation() {}
}
