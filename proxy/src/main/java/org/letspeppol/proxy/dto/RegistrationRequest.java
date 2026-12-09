package org.letspeppol.proxy.dto;

public record RegistrationRequest(
        String name,
        String language,
        String country,
        String address,
        String postalCode,
        String city,
        String vatNumber,
        byte[] signedContract,
        Boolean sendOnly
) {
    public RegistrationRequest {
        sendOnly = Boolean.TRUE.equals(sendOnly);
    }

    public RegistrationRequest(String name, String language, String country, String address, String postalCode, String city, String vatNumber, byte[] signedContract) {
        this(name, language, country, address, postalCode, city, vatNumber, signedContract, false);
    }

    public RegistrationRequest(String name, String language, String country, String address, String postalCode, String city, String vatNumber) {
        this(name, language, country, address, postalCode, city, vatNumber, null);
    }

    public RegistrationRequest(String name, String language, String country) {
        this(name, language, country, null, null, null, null);
    }
}
