package com.leaselens.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * API Gateway request body:
 * {"objectKey": "<s3 key of the already-uploaded PDF>", "licenseKey": "<optional, see T18>"}.
 * The license key travels in the body, never the URL, so it stays out of access logs and referrers.
 */
// A newer frontend may send fields this version doesn't know yet; that is not a bad request.
@JsonIgnoreProperties(ignoreUnknown = true)
public class AnalyzeContractRequest {

    private String objectKey;
    private String licenseKey;
    // Boolean (not boolean) so an absent field is distinguishable from an explicit false.
    private Boolean disclaimerAccepted;
    private String disclaimerVersion;
    private Boolean transferConsent;

    public Boolean getTransferConsent() {
        return transferConsent;
    }

    public void setTransferConsent(Boolean transferConsent) {
        this.transferConsent = transferConsent;
    }

    public Boolean getDisclaimerAccepted() {
        return disclaimerAccepted;
    }

    public void setDisclaimerAccepted(Boolean disclaimerAccepted) {
        this.disclaimerAccepted = disclaimerAccepted;
    }

    public String getDisclaimerVersion() {
        return disclaimerVersion;
    }

    public void setDisclaimerVersion(String disclaimerVersion) {
        this.disclaimerVersion = disclaimerVersion;
    }

    public String getObjectKey() {
        return objectKey;
    }

    public void setObjectKey(String objectKey) {
        this.objectKey = objectKey;
    }

    public String getLicenseKey() {
        return licenseKey;
    }

    public void setLicenseKey(String licenseKey) {
        this.licenseKey = licenseKey;
    }
}
