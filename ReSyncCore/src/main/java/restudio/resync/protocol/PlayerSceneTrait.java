package restudio.resync.protocol;

public enum PlayerSceneTrait {
    VARIANT("variant", Kind.KEY),
    NUMBER("Variant", Kind.NUMBER),
    COLOR("Color", Kind.NUMBER),
    COLLAR("CollarColor", Kind.NUMBER),
    TAME("Tame"),
    ANGRY("Angry"),
    SITTING("Sitting"),
    SHEARED("Sheared"),
    TYPE("Type", Kind.TEXT),
    RABBIT("RabbitType", Kind.NUMBER),
    NAME("CustomName", Kind.TEXT),
    GENE("MainGene", Kind.TEXT),
    SIZE("size", Kind.NUMBER),
    PUFF("PuffState", Kind.NUMBER),
    SALMON("type", Kind.TEXT),
    VILLAGE("VillagerData.type", Kind.KEY),
    PROFESSION("VillagerData.profession", Kind.KEY),
    LEVEL("VillagerData.level", Kind.NUMBER),
    SADDLE("Saddle"),
    ARMOR("equipment.body", Kind.KEY),
    WEATHER("weather_state", Kind.TEXT),
    SLEEPING("Sleeping"),
    SHIVERING("Shivering"),
    NECTAR("HasNectar"),
    STUNG("HasStung"),
    PUMPKIN("Pumpkin"),
    POWERED("powered"),
    LEFT_HORN("HasLeftHorn"),
    RIGHT_HORN("HasRightHorn"),
    RESTING("isResting"),
    JEB("Jeb"),
    FLYING("isFlying"),
    DANCING("isPartyParrot"),
    SCARED("Scared"),
    EATING("Eating"),
    BOGGED("sheared"),
    CRACKS("Crackiness", Kind.TEXT),
    CHARGING("Charging"),
    FIREBALL("IsCharging"),
    ACTIVE("active"),
    INVULNERABLE("Invulnerable"),
    ARMORED("Armored"),
    SWIMMING("isSwimming"),
    ITEM("item", Kind.KEY),
    COUNT("count", Kind.NUMBER),
    VISUAL("visual", Kind.VISUAL),
    IN_GROUND("inGround"),
    CRITICAL("critical"),
    TIPPED("potionColor", Kind.NUMBER),
    GLINT("glint"),
    CHARGED("charged"),
    AGE("age", Kind.NUMBER),
    DISPLAY_MATRIX("transformation", Kind.MATRIX),
    DISPLAY_ITEM("item_display", Kind.TEXT),
    DISPLAY_BLOCK("block_state", Kind.TEXT),
    BILLBOARD("billboard", Kind.TEXT),
    FULL_BRIGHT("fullBright");

    public enum Kind { FLAG, NUMBER, TEXT, KEY, VISUAL, MATRIX }

    private static final PlayerSceneTrait[] TRAITS = values();
    private final String tag;
    private final Kind kind;

    PlayerSceneTrait(String tag) {
        this(tag, Kind.FLAG);
    }

    PlayerSceneTrait(String tag, Kind kind) {
        this.tag = tag;
        this.kind = kind;
    }

    public String tag() { return tag; }
    public Kind kind() { return kind; }
    public int code() { return ordinal() + 1; }

    public static PlayerSceneTrait fromCode(int code) {
        if (code == 0 || code < -TRAITS.length || code > TRAITS.length) throw new IllegalArgumentException("Invalid Scene Trait");
        return TRAITS[Math.abs(code) - 1];
    }
}
