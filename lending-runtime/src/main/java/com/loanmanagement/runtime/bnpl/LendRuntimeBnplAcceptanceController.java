package com.loanmanagement.runtime.bnpl;

import com.loanmanagement.bnpl.infrastructure.adapter.funding.SimulatedInFamilyFundingAdapter;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/acceptance/bnpl/funding-refs")
public class LendRuntimeBnplAcceptanceController {

    private final SimulatedInFamilyFundingAdapter fundingAdapter;

    public LendRuntimeBnplAcceptanceController(SimulatedInFamilyFundingAdapter fundingAdapter) {
        this.fundingAdapter = fundingAdapter;
    }

    @PutMapping("/{fundingRef}")
    @PreAuthorize("hasAuthority('SCOPE_lend.bnpl.write')")
    public ResponseEntity<Void> setFundingRefDeclined(
            @PathVariable("fundingRef") String fundingRef,
            @RequestBody DeclineStateRequest req) {
        boolean declined = req != null && req.declined();
        if (declined) {
            fundingAdapter.markFundingRefDeclined(fundingRef);
        } else {
            fundingAdapter.clearFundingRefDeclined(fundingRef);
        }
        return ResponseEntity.noContent().build();
    }

    public record DeclineStateRequest(boolean declined) {
    }
}
