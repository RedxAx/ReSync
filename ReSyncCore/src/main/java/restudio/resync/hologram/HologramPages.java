package restudio.resync.hologram;

import restudio.resync.hologram.HologramDefinition.Page;
import restudio.resync.hologram.HologramDefinition.Transform;
import restudio.resync.hologram.HologramDefinition.Vector;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public final class HologramPages {
    public record State(double opacity, Transform transform, boolean active) {
        public static final State VISIBLE = new State(1, Transform.IDENTITY, true);
        public static final State HIDDEN = new State(0, Transform.IDENTITY, false);

        public State {
            if (!Double.isFinite(opacity) || opacity < 0 || opacity > 1) throw new IllegalArgumentException("Page opacity must be between zero and one");
            Objects.requireNonNull(transform);
        }
    }

    public record Playback(List<String> pages, boolean automatic, int page, int next, int cyclePage, double cycleStart,
                           double switchStart, double switchDuration, String switchStyle, List<State> departing, List<State> destinations) {
        public Playback {
            pages = List.copyOf(pages);
            departing = List.copyOf(departing);
            destinations = List.copyOf(destinations);
            switchStyle = Objects.requireNonNullElse(switchStyle, "none");
            int size = pages.size();
            if (size > 16 || page < (size == 0 ? -1 : 0) || page >= size || next < (size == 0 ? -1 : 0) || next >= size
                || cyclePage < 0 || cyclePage >= Math.max(1, size) || !Double.isFinite(cycleStart) || !Double.isFinite(switchStart)
                || !Double.isFinite(switchDuration) || switchDuration < 0 || switchDuration > 1200
                || !List.of("none", "fade", "depth", "slide").contains(switchStyle)
                || departing.isEmpty() != destinations.isEmpty()
                || !departing.isEmpty() && (size < 2 || departing.size() != size || destinations.size() != size || switchDuration == 0)) {
                throw new IllegalArgumentException("Invalid Hologram Playback");
            }
        }
    }

    private final List<Page> pages;
    private final Map<String, Integer> sections;
    private final Map<String, Integer> indices;
    private final Map<String, Integer> starts;
    private final int[] ends;
    private final int cycleTicks;
    private final State[] states;
    private State[] departing;
    private State[] destinations;
    private boolean automatic;
    private boolean switching;
    private double switchStart;
    private double switchDuration;
    private String switchStyle;
    private double cycleStart;
    private double sampledTick = Double.NaN;
    private int cyclePage;
    private int page = -1;
    private int next = -1;
    private double progress;
    private Playback playback;

    public HologramPages(HologramDefinition definition) {
        Objects.requireNonNull(definition);
        pages = definition.pages();
        automatic = definition.pageMode().equals("automatic");
        Map<String, Integer> sections = new HashMap<>();
        Map<String, Integer> indices = new HashMap<>();
        Map<String, Integer> starts = new HashMap<>();
        ends = new int[pages.size()];
        states = new State[pages.size()];
        Arrays.fill(states, State.HIDDEN);
        int duration = 0;
        for (int index = 0; index < pages.size(); index++) {
            Page page = pages.get(index);
            indices.put(page.id(), index);
            starts.put(page.id(), duration);
            for (String section : page.sections()) sections.put(section, index);
            duration += page.holdTicks() + (pages.size() > 1 ? transitionTicks(page) : 0);
            ends[index] = duration;
        }
        this.sections = Map.copyOf(sections);
        this.indices = Map.copyOf(indices);
        this.starts = Map.copyOf(starts);
        cycleTicks = duration;
        if (!pages.isEmpty()) hold(0);
        update(0);
    }

    public int cycleTicks() { return cycleTicks; }
    public double cycleTick() { return cycleTicks == 0 || Double.isNaN(sampledTick) ? 0 : cyclePosition(sampledTick); }
    public int page() { return page; }
    public int nextPage() { return next; }
    public double progress() { return progress; }
    public int startTick(String id) { return starts.getOrDefault(id, 0); }
    public boolean automatic() { return automatic; }
    public boolean transitioning() { return switching || automatic && progress > 0; }
    public String pageId() { return page < 0 ? "" : pages.get(page).id(); }
    public String targetPageId() { return transitioning() ? pages.get(next).id() : pageId(); }

    public State section(String id) {
        Integer index = sections.get(id);
        return index == null ? State.VISIBLE : states[index];
    }

    public Playback playback() {
        if (playback == null) playback = new Playback(pages.stream().map(Page::id).toList(), automatic, page, next, cyclePage, cycleStart,
            switching ? switchStart : 0, switching ? switchDuration : 0, switching ? switchStyle : "none",
            switching ? List.of(departing) : List.of(), switching ? List.of(destinations) : List.of());
        return playback;
    }

    public void restore(Playback value, double tick) {
        Objects.requireNonNull(value);
        if (!Double.isFinite(tick) || !pages.stream().map(Page::id).toList().equals(value.pages())) throw new IllegalArgumentException("Hologram Playback Pages Changed");
        automatic = value.automatic();
        page = value.page();
        next = value.next();
        cyclePage = value.cyclePage();
        cycleStart = value.cycleStart();
        switchStart = value.switchStart();
        switchDuration = value.switchDuration();
        switchStyle = value.switchStyle();
        switching = !value.departing().isEmpty();
        departing = switching ? value.departing().toArray(State[]::new) : null;
        destinations = switching ? value.destinations().toArray(State[]::new) : null;
        if (!switching && page >= 0) hold(page);
        sampledTick = Double.NaN;
        playback = value;
        update(tick);
    }

    public void switchTo(String id, double tick) {
        Integer selected = id == null ? null : indices.get(id);
        if (selected == null) throw new IllegalArgumentException("Hologram page does not exist: " + id);
        update(tick);
        playback = null;
        boolean active = transitioning();
        int source = active ? next : page;
        boolean same = selected == source;
        boolean wasAutomatic = automatic;
        automatic = false;
        if (switching && same) return;
        if (!active && same) {
            hold(selected);
            return;
        }
        Page origin = pages.get(same ? page : source);
        double duration = transitionTicks(origin);
        String transition = origin.transition();
        if (same && wasAutomatic) duration *= 1 - progress;
        if (active && duration <= 0) {
            transition = switching ? switchStyle : pages.get(page).transition();
            duration = Math.max(1, (switching ? switchDuration : transitionTicks(pages.get(page))) * (1 - progress));
        }
        begin(selected, tick, duration, transition);
    }

    public void next(double tick) {
        step(1, tick);
    }

    public void previous(double tick) {
        step(-1, tick);
    }

    private void step(int direction, double tick) {
        update(tick);
        if (pages.isEmpty()) throw new IllegalArgumentException("This hologram has no pages");
        int selected = transitioning() ? next : page;
        switchTo(pages.get(Math.floorMod(selected + direction, pages.size())).id(), tick);
    }

    public void automatic(boolean enabled, double tick) {
        update(tick);
        if (automatic == enabled) return;
        playback = null;
        boolean active = transitioning();
        automatic = enabled;
        if (enabled) {
            if (!switching) {
                cyclePage = Math.max(0, page);
                cycleStart = tick;
                sampledTick = Double.NaN;
                update(tick);
            }
        } else if (!switching && active) {
            Page origin = pages.get(page);
            begin(next, tick, transitionTicks(origin) * (1 - progress), origin.transition());
        } else if (!switching && page >= 0) hold(page);
    }

    public void restore(String id, boolean automatic, double tick) {
        if (!Double.isFinite(tick)) throw new IllegalArgumentException("Page time must be finite");
        Integer selected = id == null ? null : indices.get(id);
        if (selected == null && !pages.isEmpty()) throw new IllegalArgumentException("Hologram page does not exist: " + id);
        playback = null;
        this.automatic = automatic;
        cycleStart = tick;
        cyclePage = selected == null ? 0 : selected;
        sampledTick = Double.NaN;
        if (selected != null) hold(selected);
        update(tick);
    }

    public void update(double tick) {
        if (!Double.isFinite(tick)) throw new IllegalArgumentException("Page time must be finite");
        if (sampledTick == tick) return;
        sampledTick = tick;
        if (pages.size() < 2) {
            if (!pages.isEmpty()) hold(0);
            return;
        }
        if (switching) {
            progress = Math.max(0, Math.min(1, (tick - switchStart) / switchDuration));
            double amount = smooth(progress);
            for (int index = 0; index < states.length; index++) states[index] = blend(departing[index], destinations[index], amount);
            if (progress < 1) return;
            cyclePage = next;
            cycleStart = switchStart + switchDuration;
            hold(next);
        }
        if (!automatic) return;
        double position = cyclePosition(tick);
        int index = 0;
        while (position >= ends[index]) index++;
        Page selected = pages.get(index);
        int start = index == 0 ? 0 : ends[index - 1];
        int transition = transitionTicks(selected);
        double fraction = transition == 0 ? 0 : Math.max(0, Math.min(1, (position - start - selected.holdTicks()) / transition));
        page = index;
        next = (index + 1) % pages.size();
        progress = fraction;
        Arrays.fill(states, State.HIDDEN);
        states[page] = fraction == 0 ? State.VISIBLE : state(selected.transition(), smooth(fraction), false);
        if (fraction > 0) states[next] = state(selected.transition(), smooth(fraction), true);
    }

    private double cyclePosition(double tick) {
        double position = tick - cycleStart + startTick(pages.get(cyclePage).id());
        return ((position % cycleTicks) + cycleTicks) % cycleTicks;
    }

    private void begin(int selected, double tick, double duration, String transition) {
        sampledTick = Double.NaN;
        if (duration <= 0 || transition.equals("none")) {
            hold(selected);
            cyclePage = selected;
            cycleStart = tick;
            return;
        }
        departing = states.clone();
        destinations = new State[states.length];
        for (int index = 0; index < states.length; index++) {
            if (index == selected) {
                if (!departing[index].active()) departing[index] = state(transition, 0, true);
                destinations[index] = State.VISIBLE;
            } else destinations[index] = state(transition, 1, false);
        }
        switchStart = tick;
        switchDuration = duration;
        cyclePage = selected;
        cycleStart = tick + duration;
        switchStyle = transition;
        next = selected;
        progress = 0;
        switching = true;
    }

    private void hold(int index) {
        page = index;
        next = index;
        progress = 0;
        switching = false;
        departing = null;
        destinations = null;
        Arrays.fill(states, State.HIDDEN);
        states[index] = State.VISIBLE;
    }

    private static int transitionTicks(Page page) {
        return page.transition().equals("none") ? 0 : page.transitionTicks();
    }

    private static double smooth(double fraction) {
        return Math.max(0, Math.min(1, fraction * fraction * (3 - 2 * fraction)));
    }

    private static State blend(State first, State last, double amount) {
        if (amount == 0) return first;
        if (amount == 1) return last;
        double opacity = first.opacity() + (last.opacity() - first.opacity()) * amount;
        Transform transform = new Transform(blend(first.transform().translation(), last.transform().translation(), amount),
            blend(first.transform().rotation(), last.transform().rotation(), amount), blend(first.transform().scale(), last.transform().scale(), amount));
        return new State(opacity, transform, opacity > 0);
    }

    private static Vector blend(Vector first, Vector last, double amount) {
        return new Vector(first.x() + (last.x() - first.x()) * amount, first.y() + (last.y() - first.y()) * amount,
            first.z() + (last.z() - first.z()) * amount);
    }

    private static State state(String transition, double amount, boolean entering) {
        double opacity = entering ? amount : 1 - amount;
        Transform pose = switch (transition) {
            case "depth" -> new Transform(new Vector(0, 0, -0.35 * (1 - opacity)), Vector.ZERO,
                new Vector(0.8 + 0.2 * opacity, 0.8 + 0.2 * opacity, 0.8 + 0.2 * opacity));
            case "slide" -> new Transform(new Vector(entering ? 0.8 * (1 - amount) : -0.8 * amount, 0, 0), Vector.ZERO, Vector.ONE);
            default -> Transform.IDENTITY;
        };
        return new State(opacity, pose, opacity > 0);
    }
}
