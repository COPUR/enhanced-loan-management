package com.loanmanagement.bnpl.application.view;

import java.util.List;

public record BnplPurchaseListView(
        List<BnplPurchaseView> items
) {
}
