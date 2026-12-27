package gecko.core.io;

/**
 * Records source input or normalization evidence that needs a diagnostic.
 *
 * @param code stable diagnostic code
 * @param domain affected circuit domain, or null for a global setting
 * @param component affected component, or null for a global setting
 * @param message diagnostic explanation
 * @param sourceLocation saved input location
 * @param unsupported true when the input needs unsupported execution behavior
 * @param parameterPath affected configuration path, or null when none applies
 */
public record ImportIssue(String code, String domain, String component, String message,
                          String sourceLocation, boolean unsupported, String parameterPath) {
    /**
     * Creates import evidence without a configuration path.
     *
     * @param code stable diagnostic code
     * @param domain affected circuit domain
     * @param component affected component
     * @param message diagnostic explanation
     * @param sourceLocation saved input location
     * @param unsupported true when the input needs unsupported execution behavior
     */
    public ImportIssue(String code, String domain, String component, String message,
                       String sourceLocation, boolean unsupported) {
        this(code, domain, component, message, sourceLocation, unsupported, null);
    }

    /** Code of a block parameter that the child sheet does not read. */
    public static final String UNUSED_OVERRIDE = "UNUSED_PARAMETER_OVERRIDE";

    /** Code of an analysis option that sets a tolerance, a method or an output format of the source simulator. */
    public static final String IGNORED_OPTION = "IGNORED_OPTION";

    /** Code of a directive that evaluates results, or gives a start hint for the operating point. */
    public static final String IGNORED_DIRECTIVE = "IGNORED_DIRECTIVE";

    /** Code of a model parameter that the native law does not use. */
    public static final String IGNORED_MODEL_PARAMETER = "IGNORED_MODEL_PARAMETER";

    /** True for a conversion note, which records ignored input and does not stop execution. */
    public boolean note() {
        return java.util.Set.of(UNUSED_OVERRIDE, IGNORED_OPTION, IGNORED_DIRECTIVE, IGNORED_MODEL_PARAMETER).contains(code);
    }
}