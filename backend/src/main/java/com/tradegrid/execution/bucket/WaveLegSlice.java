package com.tradegrid.execution.bucket;

import com.tradegrid.domain.OptionType;
import com.tradegrid.domain.OrderSide;
import com.tradegrid.domain.ProductType;

import java.math.BigDecimal;

public record WaveLegSlice(
        String waveLegId,
        String legId,
        String tradingSymbol,
        OptionType optionType,
        ProductType product,
        OrderSide side,
        int lots,
        int quantity,
        int filledQty,
        BigDecimal limitPrice,
        boolean useChaser,
        String orderId,
        String chaserId,
        WaveLegStatus status,
        int retryCount,
        String message
) {
    public WaveLegSlice withUpdated(
            int newFilledQty,
            String newOrderId,
            String newChaserId,
            WaveLegStatus newStatus,
            int newRetryCount,
            String newMessage
    ) {
        return withUpdatedAndPrice(
                newFilledQty,
                limitPrice,
                newOrderId,
                newChaserId,
                newStatus,
                newRetryCount,
                newMessage
        );
    }

    public WaveLegSlice withUpdatedAndPrice(
            int newFilledQty,
            BigDecimal newLimitPrice,
            String newOrderId,
            String newChaserId,
            WaveLegStatus newStatus,
            int newRetryCount,
            String newMessage
    ) {
        return new WaveLegSlice(
                waveLegId,
                legId,
                tradingSymbol,
                optionType,
                product,
                side,
                lots,
                quantity,
                newFilledQty,
                newLimitPrice,
                useChaser,
                newOrderId,
                newChaserId,
                newStatus,
                newRetryCount,
                newMessage
        );
    }

    public WaveLegSlice withModifiedOrder(
            int newLots,
            int newQuantity,
            BigDecimal newLimitPrice,
            boolean newUseChaser,
            String newMessage
    ) {
        return new WaveLegSlice(
                waveLegId,
                legId,
                tradingSymbol,
                optionType,
                product,
                side,
                newLots,
                newQuantity,
                filledQty,
                newLimitPrice,
                newUseChaser,
                orderId,
                chaserId,
                status,
                retryCount,
                newMessage
        );
    }
}
