package com.leaselens.service;

import com.leaselens.model.AnalysisResult;

/** Analyzes rental contract text and returns a structured, Spanish-language result. */
public interface ContractAnalysisService {

    /**
     * @param contractText normalized text extracted from the uploaded PDF
     * @return structured analysis (summary + findings)
     * @throws ServiceException if the underlying analysis call fails or returns unparseable output
     */
    AnalysisResult analyze(String contractText);

    /**
     * As {@link #analyze(String)}, but on a specific model instead of the configured default
     * ({@code null} means the default). Implementations that have no notion of a model ignore it.
     */
    default AnalysisResult analyze(String contractText, String model) {
        return analyze(contractText);
    }

    /**
     * What, besides the contract text, a cached result depends on; {@code null} for nothing.
     */
    default String cacheNamespace(String modelOverride) {
        return modelOverride;
    }
}
