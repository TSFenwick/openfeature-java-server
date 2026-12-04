package com.launchdarkly.openfeature.serverprovider;

import com.launchdarkly.logging.LDLogger;
import com.launchdarkly.sdk.EvaluationDetail;
import com.launchdarkly.sdk.EvaluationReason;
import com.launchdarkly.sdk.LDValue;
import dev.openfeature.sdk.ErrorCode;
import dev.openfeature.sdk.ImmutableMetadata;
import dev.openfeature.sdk.ProviderEvaluation;
import dev.openfeature.sdk.Reason;
import dev.openfeature.sdk.Value;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Converts an EvaluationDetail into an OpenFeature ResolutionDetails.
 */
class EvaluationDetailConverter {
    private static final String VARIATION_INDEX_KEY = "variationIndex";
    private static final String IN_EXPERIMENT_KEY = "inExperiment";
    private static final String RULE_INDEX_KEY = "ruleIndex";
    private static final String RULE_ID_KEY = "ruleId";
    private static final String PREREQUISITE_KEY_KEY = "prerequisiteKey";
    private static final String BIG_SEGMENTS_STATUS_KEY = "bigSegmentsStatus";
    private static final int CACHED_VARIATIONS = 16;
    private static final int MAX_CACHED_REASONS = 1000;

    LDLogger logger;
    LDValueConverter ldValueConverter;

    // Flag metadata depends only on the reason and the variation, and the SDK gives the same reasons
    // again and again. So the converter builds the metadata for each reason and variation one time.
    private final ConcurrentHashMap<EvaluationReason, ImmutableMetadata[]> flagMetadataByReason =
            new ConcurrentHashMap<>();

    public EvaluationDetailConverter(LDLogger logger) {
        this.logger = logger;
        this.ldValueConverter = new LDValueConverter(logger);
    }

    /**
     * This method can convert types other than Structures or Arrays.
     *
     * @param detail The detail to convert to a provider detail.
     * @param <T>    The type of the evaluation result.
     * @return The provider detail.
     */
    public <T> ProviderEvaluation<T> toEvaluationDetails(EvaluationDetail<T> detail) {
        T value = detail.getValue();
        EvaluationReason reason = detail.getReason();
        boolean isDefault = detail.isDefaultValue();
        int variationIndex = detail.getVariationIndex();

        return getProviderEvaluation(value, reason, isDefault, variationIndex);
    }

    /**
     * Convert Array and Structure type results.
     * There are two different methods there isn't specialization, so there will need to be runtime decision
     * about which method to call. This should be based on the method called in the provider interface.
     * @param detail The detail to convert.
     * @return The converted detail.
     */
    public ProviderEvaluation<Value> toEvaluationDetailsLdValue(EvaluationDetail<LDValue> detail) {
        Value value = ldValueConverter.toValue(detail.getValue());
        EvaluationReason reason = detail.getReason();
        boolean isDefault = detail.isDefaultValue();
        int variationIndex = detail.getVariationIndex();

        return getProviderEvaluation(value, reason, isDefault, variationIndex);
    }

    private <T> ProviderEvaluation<T> getProviderEvaluation(T value, EvaluationReason reason, boolean isDefault, int variationIndex) {
        var builder = ProviderEvaluation.<T>builder()
                .value(value)
                .reason(KindToString(reason.getKind()));
        if (reason.getKind() == EvaluationReason.Kind.ERROR) {
            builder.errorCode(ErrorKindToErrorCode(reason.getErrorKind()));
        }
        if (!isDefault) {
            builder.variant(String.valueOf(variationIndex));
        }
        builder.flagMetadata(FlagMetadata(reason, isDefault, variationIndex));

        return builder.build();
    }

    private ImmutableMetadata FlagMetadata(EvaluationReason reason, boolean isDefault, int variationIndex) {
        int slot = isDefault ? 0 : variationIndex + 1;
        // An error reason can hold an exception, so error reasons rarely repeat.
        if (reason.getKind() == EvaluationReason.Kind.ERROR || slot < 0 || slot >= CACHED_VARIATIONS) {
            return BuildFlagMetadata(reason, isDefault, variationIndex);
        }
        ImmutableMetadata[] metadataBySlot = flagMetadataByReason.get(reason);
        if (metadataBySlot == null) {
            // Flag changes replace rules and their reasons, so clear the cache before it grows without limit.
            if (flagMetadataByReason.size() >= MAX_CACHED_REASONS) {
                flagMetadataByReason.clear();
            }
            metadataBySlot = flagMetadataByReason.computeIfAbsent(
                    reason, key -> new ImmutableMetadata[CACHED_VARIATIONS]);
        }
        ImmutableMetadata metadata = metadataBySlot[slot];
        if (metadata == null) {
            // Two threads can both build the same metadata here. Either result is correct.
            metadata = BuildFlagMetadata(reason, isDefault, variationIndex);
            metadataBySlot[slot] = metadata;
        }
        return metadata;
    }

    private static ImmutableMetadata BuildFlagMetadata(EvaluationReason reason, boolean isDefault, int variationIndex) {
        var builder = ImmutableMetadata.builder();
        if (!isDefault) {
            builder.addInteger(VARIATION_INDEX_KEY, variationIndex);
        }
        if (reason.isInExperiment()) {
            builder.addBoolean(IN_EXPERIMENT_KEY, true);
        }
        if (reason.getKind() == EvaluationReason.Kind.RULE_MATCH) {
            builder.addInteger(RULE_INDEX_KEY, reason.getRuleIndex());
            if (reason.getRuleId() != null) {
                builder.addString(RULE_ID_KEY, reason.getRuleId());
            }
        }
        if (reason.getPrerequisiteKey() != null) {
            builder.addString(PREREQUISITE_KEY_KEY, reason.getPrerequisiteKey());
        }
        if (reason.getBigSegmentsStatus() != null) {
            builder.addString(BIG_SEGMENTS_STATUS_KEY, reason.getBigSegmentsStatus().name());
        }

        return builder.build();
    }

    private static String KindToString(EvaluationReason.Kind kind) {
        switch (kind) {
            case OFF:
                return Reason.DISABLED.toString();
            case TARGET_MATCH:
                return Reason.TARGETING_MATCH.toString();
            case ERROR:
                return Reason.ERROR.toString();
            case FALLTHROUGH:
                // Intentional fallthrough
            case RULE_MATCH:
                // Intentional fallthrough
            case PREREQUISITE_FAILED:
                // Intentional fallthrough
            default:
                return kind.toString();
        }
    }

    private static ErrorCode ErrorKindToErrorCode(EvaluationReason.ErrorKind errorKind) {
        switch (errorKind) {
            case CLIENT_NOT_READY:
                return ErrorCode.PROVIDER_NOT_READY;
            case FLAG_NOT_FOUND:
                return ErrorCode.FLAG_NOT_FOUND;
            case MALFORMED_FLAG:
                return ErrorCode.PARSE_ERROR;
            case USER_NOT_SPECIFIED:
                return ErrorCode.TARGETING_KEY_MISSING;
            case WRONG_TYPE:
                return ErrorCode.TYPE_MISMATCH;
            case EXCEPTION:
                // Intentional fallthrough
            default:
                return ErrorCode.GENERAL;
        }
    }
}
