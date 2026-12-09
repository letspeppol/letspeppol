package org.letspeppol.kyc.dto;

public record RegistrationRequest(
        String name,
        String language,
        String country,
        String address,
        String postalCode,
        String city,
        String vatNumber,
        byte[] signedContract,
        boolean sendOnly
) {
    public RegistrationRequest(String name, String language, String country, String address, String postalCode, String city, String vatNumber, byte[] signedContract) {
        this(name, language, country, address, postalCode, city, vatNumber, signedContract, false);
    }
}
