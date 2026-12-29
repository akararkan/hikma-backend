package ak.dev.nibras.app.sharing;

/**
 * The share permission matrix of brief §10.1 as ONE pure function. The server decides, the client never guesses.
 *
 * <pre>
 *                    send  story  link  system  qr   save
 *  public post/reel   yes   owner  yes    yes   flag  no
 *  friends-only       yes*  no     NO     no    no    no      (* only to people who can see it — enforced per recipient)
 *  own story          yes   no     no     no    no    no
 *  someone's story    no    no     no     no    no    no
 *  profile            yes   no     yes    yes   flag  no
 *  tag page           yes   no     yes    yes   no    no
 *  pending/rejected   no    no     no     no    no    no
 * </pre>
 * "Allow sharing" off (owner setting): everyone but the owner loses every action ("SHARING_DISABLED").
 */
public final class ShareMatrix {

    private ShareMatrix() {}

    public enum Visibility { PUBLIC, FOLLOWERS_ONLY, ONLY_ME }

    public enum Unavailable { NOT_FOUND, NOT_APPROVED, NOT_VISIBLE, REMOVED, SHARING_DISABLED, BLOCKED }

    public record Actions(boolean sendInApp, boolean addToStory, boolean copyLink, boolean systemShare, boolean qr, boolean save) {
        public static final Actions NONE = new Actions(false, false, false, false, false, false);
    }

    /** @param shareable false → nothing is offered and {@code unavailable} says why */
    public record Options(boolean shareable, Unavailable unavailable, Actions allowed, java.util.Map<String, String> reasons) {}

    public record Input(ShareContentType type, Visibility visibility, boolean viewerIsOwner, boolean approved,
                        boolean sharingAllowed, boolean storyReshareAllowed, boolean qrEnabled) {}

    public static Options options(Input in) {
        if (!in.approved()) return no(Unavailable.NOT_APPROVED);
        switch (in.type()) {
            case PROFILE:
                return yes(new Actions(true, false, true, true, in.qrEnabled(), false), reasons("addToStory", "NOT_SUPPORTED"));
            case TAG:
                return yes(new Actions(true, false, true, true, false, false), reasons("addToStory", "NOT_SUPPORTED"));
            case STORY:
                if (!in.viewerIsOwner()) return no(Unavailable.NOT_VISIBLE);
                return yes(new Actions(true, false, false, false, false, false), reasons("addToStory", "OWN_STORY", "copyLink", "OWN_STORY"));
            default:
                break;
        }
        // POST / REEL
        if (in.visibility() == Visibility.ONLY_ME) return no(Unavailable.NOT_VISIBLE);
        if (!in.sharingAllowed() && !in.viewerIsOwner()) return no(Unavailable.SHARING_DISABLED);
        if (in.visibility() == Visibility.FOLLOWERS_ONLY) {
            return yes(new Actions(true, false, false, false, false, false),
                    reasons("addToStory", "FRIENDS_ONLY", "copyLink", "FRIENDS_ONLY", "systemShare", "FRIENDS_ONLY", "qr", "FRIENDS_ONLY"));
        }
        boolean story = in.storyReshareAllowed() && (in.sharingAllowed() || in.viewerIsOwner());
        java.util.Map<String, String> r = new java.util.HashMap<>();
        if (!story) r.put("addToStory", "OWNER_DISABLED");
        if (!in.qrEnabled()) r.put("qr", "NOT_SUPPORTED");
        return yes(new Actions(true, story, true, true, in.qrEnabled(), false), r);
    }

    private static Options no(Unavailable why) { return new Options(false, why, Actions.NONE, java.util.Map.of()); }
    private static Options yes(Actions a, java.util.Map<String, String> r) { return new Options(true, null, a, r); }
    private static java.util.Map<String, String> reasons(String... kv) {
        java.util.Map<String, String> m = new java.util.LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }
}
