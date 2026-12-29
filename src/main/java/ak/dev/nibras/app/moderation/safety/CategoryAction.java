package ak.dev.nibras.app.moderation.safety;

/** Per category and band action of the owner's policy matrix (spec §6.4). BLOCK is only honoured for categories in {@code autoRejectCategories}. */
public enum CategoryAction { ALLOW, REVIEW, BLOCK }
