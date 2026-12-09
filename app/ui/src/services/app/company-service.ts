import {resolve} from '@aurelia/kernel';
import {singleton} from "aurelia";
import {AppApi} from "./app-api";
import {CompanyGroup} from "./welcome-notification-service";
import {VatRuleset} from "./vat-rules";

export interface CompanyDto {
    peppolId: string,
    identifier: string,
    vatNumber?: string,
    name: string,
    displayName: string,
    subscriber: string,
    subscriberEmail: string,
    paymentTerms: string,
    iban: string,
    bic: string,
    paymentAccountName: string,
    vatRuleset: VatRuleset,
    lastInvoiceReference: string,
    lastCreditNoteReference: string,
    peppolActive: boolean,
    enableEmailNotification: boolean,
    addAttachmentToNotification: boolean,
    addPdfToSendingInvoice: boolean,
    emailNotificationCcListIncoming?: string,
    emailNotificationCcListOutgoing?: string,
    companyGroup: CompanyGroup,
    registeredOffice: Address
}

export interface PeppolRegistrationDto {
    peppolId: string;
    peppolActive: boolean;
    accessPoint: string | null;
    defaultAccessPoint?: string | null;
    supportsSendOnly?: boolean | null;
}

export interface PeppolSettings {
    receiveDocuments: boolean;
    receivingSmpUrl?: string | null;
    receivingSetupRequired?: boolean | null;
}

export interface Address {
    city?: string,
    postalCode?: string,
    street?: string,
    houseNumber?: string,
    countryCode?: string
}

@singleton()
export class CompanyService {
    private appApi = resolve(AppApi);
    public myCompany: CompanyDto;

    async getPeppolRegistration(): Promise<PeppolRegistrationDto> {
        const response = await this.appApi.httpClient.get('/sapi/company/peppol-registration');
        return response.json();
    }

    async getPeppolSettings(): Promise<PeppolSettings> {
        const response = await this.appApi.httpClient.get('/sapi/company/peppol-registration/settings');
        return response.json();
    }

    async getReceivingAvailability(): Promise<PeppolSettings> {
        const response = await this.appApi.httpClient.get('/sapi/company/peppol-registration/receiving-availability');
        return response.json();
    }

    async updatePeppolSettings(settings: PeppolSettings): Promise<PeppolSettings> {
        const response = await this.appApi.httpClient.put('/sapi/company/peppol-registration/settings', JSON.stringify(settings));
        return response.json();
    }

    async getAndSetMyCompanyForToken() : Promise<CompanyDto> {
        this.myCompany = await this.appApi.httpClient.get(`/sapi/company`).then(response => response.json());
        return Promise.resolve(this.myCompany);
    }

    async updateCompany(company: CompanyDto) {
        const response = await this.appApi.httpClient.put(`/sapi/company`, JSON.stringify(company) );
        this.myCompany = await response.json();
        return Promise.resolve(this.myCompany);
    }
}
