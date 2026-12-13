package com.jiejie.fahuo.auth.model;

/**
 * Authenticated mini-program consumer identity.
 * OpenID is deliberately excluded from the access token and API principal.
 */
public record ConsumerPrincipal(
        long customerId,
        long merchantId,
        String displayName,long authVersion
) {
    public ConsumerPrincipal(long customerId,long merchantId,String displayName){this(customerId,merchantId,displayName,0L);}
}
