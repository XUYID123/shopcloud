package org.spring.shopcart.controller;

import jakarta.servlet.http.HttpServletRequest;
import org.spring.shopcart.service.CartDeductionService;
import org.spring.shopcommon.checkout.CartDeduction;
import org.spring.shopcommon.exception.BusinessException;
import org.spring.shopcommon.exception.ErrorCode;
import org.spring.shopcommon.internalauth.InternalIdentity;
import org.spring.shopcommon.result.Result;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
class CartDeductionController {
    private final CartDeductionService service;

    CartDeductionController(CartDeductionService service) {
        this.service = service;
    }

    @PutMapping(path = CartDeduction.PATH, consumes = "application/json")
    Result<Void> deduct(HttpServletRequest request, @PathVariable("fingerprint") String fingerprint,
                        @RequestBody CartDeduction command) {
        if (!(request.getAttribute(InternalIdentity.ATTRIBUTE) instanceof InternalIdentity identity)
                || !"service".equals(identity.kind()) || !command.fingerprint().equals(fingerprint)) {
            throw new BusinessException(ErrorCode.FORBIDDEN);
        }
        service.apply(command, fingerprint);
        return Result.success(null);
    }
}
