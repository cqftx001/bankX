package com.bankx.demo.user.repository;

import java.util.Set;

public class UserSortFields {

    private UserSortFields(){}

    public static final Set<String> ALLOWED = Set.of(
            "createdAt", "lastLoginAt", "username", "email", "status"
    );
}
