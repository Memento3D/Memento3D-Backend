package com.memento3d.customization;
import com.memento3d.customization.application.service.*;
import com.memento3d.orders.application.service.impl.OrderServiceImpl;
import com.memento3d.orders.infrastructure.persistence.repository.*;
import com.memento3d.orders.api.request.CreateOrderRequest;
import com.memento3d.orders.api.request.RequestedProductRequest;
import com.memento3d.orders.domain.model.*;
import com.memento3d.cart.domain.model.*;
import com.memento3d.cart.infrastructure.persistence.repository.CartRepository;
import com.memento3d.payment.infrastructure.persistence.repository.PaymentTransactionRepository;
import com.memento3d.identity.domain.model.Role;
import com.memento3d.shared.exception.BusinessException;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CustomPrintCheckoutTest {
    final OrderRepository orders=mock(OrderRepository.class);
    final CartRepository carts=mock(CartRepository.class);
    final com.memento3d.products.infrastructure.persistence.repository.ProductRepository products=mock(com.memento3d.products.infrastructure.persistence.repository.ProductRepository.class);
    final ModelCustomizationService models=mock(ModelCustomizationService.class);
    final PrintDesignService designs=mock(PrintDesignService.class);
    final OrderServiceImpl service=new OrderServiceImpl(orders,carts,products,mock(PaymentTransactionRepository.class),null,null,null,null,null,models,designs,new com.fasterxml.jackson.databind.ObjectMapper(),mock(com.memento3d.shared.application.service.AuditLogService.class));
    final UUID user=UUID.randomUUID(),output=UUID.randomUUID(),fit=UUID.randomUUID(),scan=UUID.randomUUID();
    CreateOrderRequest request(){return CreateOrderRequest.builder().modelOutputId(output).fitResultId(fit).customizationRevision(3L)
        .requestedHeightCm(12).idempotencyKey("custom:"+UUID.randomUUID()).recipientName("Customer").phone("0901234567").shippingAddress("Test address").build();}
    @Test void customCheckoutFreezesSavedSelectionWithoutConsumingCartOrTrustingClientPrice() {
        var cart=mock(Cart.class);when(cart.getItems()).thenReturn(List.of(mock(CartItem.class)));when(carts.findWithItemsByCustomerId(user)).thenReturn(Optional.of(cart));
        var snapshot=new FrozenDesign(output,fit,user,scan,UUID.randomUUID(),UUID.randomUUID(),3,"mvp-v1","graduation",Map.of("headwear",UUID.randomUUID()),null,List.of());
        when(models.freeze(output,fit,3L,user)).thenReturn(snapshot);when(designs.json(any())).thenReturn("{}");
        when(orders.saveAndFlush(any())).thenAnswer(call->{Order order=call.getArgument(0);order.setId(UUID.randomUUID());order.getItems().forEach(item->item.setId(UUID.randomUUID()));return order;});
        var result=service.createOrder(request(),user);
        assertEquals(BigDecimal.ZERO,result.getTotalPrice());assertEquals(scan,result.getScanId());
        verify(designs).attach(any(),any(),same(snapshot),eq(12));verify(cart,never()).clearItems();verify(carts,never()).save(any());
        var tampered=request();tampered.setTotalPrice(BigDecimal.valueOf(1));
        assertThrows(BusinessException.class,()->service.createOrder(tampered,user));
    }
    private com.memento3d.products.domain.model.Product coupleStatue(boolean active) {
        return com.memento3d.products.domain.model.Product.builder().id(UUID.randomUUID()).name("Tượng Đôi").slug("tuong-doi")
            .price(BigDecimal.valueOf(520000)).active(active).availability(com.memento3d.products.domain.model.ProductAvailability.AVAILABLE)
            .requiresPersonalModel(true).build();
    }
    private void stubCheckout() {
        when(models.freeze(output,fit,3L,user)).thenReturn(new FrozenDesign(output,fit,user,scan,UUID.randomUUID(),UUID.randomUUID(),3,"mvp-v1","graduation",Map.of(),null,List.of()));
        when(designs.json(any())).thenAnswer(call->new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(call.getArgument(0)));
        when(orders.saveAndFlush(any())).thenAnswer(call->{Order order=call.getArgument(0);order.setId(UUID.randomUUID());order.getItems().forEach(item->item.setId(UUID.randomUUID()));return order;});
    }
    @Test void customCheckoutRecordsTheChosenProductButLeavesThePriceToTheWorkshop() {
        stubCheckout();var product=coupleStatue(true);when(products.findById(product.getId())).thenReturn(Optional.of(product));
        var request=request();request.setRequestedProduct(RequestedProductRequest.builder().productId(product.getId()).quantity(2)
            .size("Standard (12-15cm)").base("Gỗ Walnut").note("Khắc 10 năm").build());
        var result=service.createOrder(request,user);var item=result.getItems().get(0);
        assertEquals("Tượng Đôi",item.getProductName());assertEquals(product.getId(),item.getProductId());
        assertEquals("Gỗ Walnut",item.getBase());assertEquals("Khắc 10 năm",item.getPersonalization());
        var chosen=(Map<?,?>)item.getCustomization().get("requestedProduct");
        assertEquals("Tượng Đôi",chosen.get("name"));assertEquals(520000,chosen.get("listedPrice"));assertEquals(2,chosen.get("quantity"));
        assertEquals("CUSTOM_PRINT_V1",item.getCustomization().get("kind"));
        assertEquals(BigDecimal.ZERO,result.getTotalPrice());assertEquals(1,item.getQuantity());
    }
    @Test void customCheckoutRejectsAProductThatIsNoLongerSold() {
        stubCheckout();var product=coupleStatue(false);when(products.findById(product.getId())).thenReturn(Optional.of(product));
        var request=request();request.setRequestedProduct(RequestedProductRequest.builder().productId(product.getId()).quantity(1).build());
        assertEquals("PRODUCT_INACTIVE",assertThrows(BusinessException.class,()->service.createOrder(request,user)).getErrorCode());
        verify(orders,never()).saveAndFlush(any());
    }
    @Test void replayWithADifferentProductChoiceIsRejected() {
        var jdbc=mock(org.springframework.jdbc.core.JdbcTemplate.class);
        var mapper=new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
        var real=new PrintDesignService(jdbc,mapper,null,null,null,null,null);
        var frozen=new FrozenDesign(output,fit,user,scan,UUID.randomUUID(),UUID.randomUUID(),3,"mvp-v1","graduation",Map.of(),null,List.of());
        UUID id=UUID.randomUUID();when(jdbc.queryForList(anyString(),eq(id))).thenReturn(List.of(Map.of("snapshot_json",real.json(frozen),"requested_height_cm",12)));
        var product=coupleStatue(true);var request=request();
        request.setRequestedProduct(RequestedProductRequest.builder().productId(product.getId()).quantity(2).build());
        var stored=RequestedProduct.of(request.getRequestedProduct(),product);
        var order=Order.builder().id(id).recipientName("Customer").phone("0901234567").shippingAddress("Test address")
            .items(List.of(OrderItem.builder().customizationSnapshot(real.json(Map.of("requestedProduct",stored))).build())).build();
        assertDoesNotThrow(()->real.assertReplay(order,request));
        request.getRequestedProduct().setQuantity(3);assertThrows(BusinessException.class,()->real.assertReplay(order,request));
        request.setRequestedProduct(null);assertThrows(BusinessException.class,()->real.assertReplay(order,request));
        order.setItems(List.of(OrderItem.builder().customizationSnapshot("{\"kind\":\"CUSTOM_PRINT_V1\"}").build()));
        assertDoesNotThrow(()->real.assertReplay(order,request));
    }
    @Test void duplicateKeyCannotReturnAnotherCustomersOrder() {
        var request=request();var other=Order.builder().id(UUID.randomUUID()).userId(UUID.randomUUID()).build();
        when(orders.findByUserIdAndIdempotencyKey(user,request.getIdempotencyKey())).thenReturn(Optional.of(other));
        assertThrows(RuntimeException.class,()->service.createOrder(request,user));verify(models,never()).freeze(any(),any(),any(),any());
    }
    @Test void customOrderCannotPayOrEnterProductionBeforeQuoteAcceptanceAndPayment() {
        UUID id=UUID.randomUUID();var order=Order.builder().id(id).userId(user).scanId(scan).status(OrderStatus.PENDING).totalPrice(BigDecimal.ZERO).build();
        when(orders.findById(id)).thenReturn(Optional.of(order));when(orders.findByIdForUpdate(id)).thenReturn(Optional.of(order));when(designs.isCustom(id)).thenReturn(true);
        assertThrows(BusinessException.class,()->service.validateOrderForPayment(id,user));
        assertThrows(BusinessException.class,()->service.updateOrderStatus(id,OrderStatus.CONFIRMED,UUID.randomUUID(),Role.ROLE_MANAGER));
        verify(orders,never()).save(any());
    }
}
