package com.ssuai.domain.meal.dto;

public enum MealClosureType {
    /** Official confirmed closure (공휴일, 휴무, 방학, 운영 안 함 등). */
    CLOSED,
    /** No menu data available yet — typically future dates or unpublished menus — or one closed
     *  corner of a restaurant that is serving meals; the reason then starts with the corner name. */
    NO_MENU
}
