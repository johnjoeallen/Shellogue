package io.shellogue.visual;

/** The output is not what this recipe is for (or a limit was hit). The caller shows the raw text instead. Carries no stack trace: it is routine. */
final class RecipeFailure extends RuntimeException {
    RecipeFailure(String message) { super(message, null, false, false); }
}
