package com.memento3d.products.domain.exception;

import com.memento3d.shared.exception.BusinessException;
import org.springframework.http.HttpStatus;

/**
 * A personalized product is printed from the customer's own 3D model, so it cannot be bought straight from the
 * catalog cart: the workshop would not know whose likeness to print. It is ordered through the custom print flow.
 */
public class PersonalModelRequiredException extends BusinessException {

    public static final String ERROR_CODE = "PERSONAL_MODEL_REQUIRED";

    public PersonalModelRequiredException(String productName) {
        super(HttpStatus.CONFLICT, ERROR_CODE,
                "Sản phẩm \"" + productName + "\" được in từ mô hình 3D của bạn. "
                        + "Hãy tạo mô hình 3D trước, rồi đặt in từ mô hình đó.");
    }
}
