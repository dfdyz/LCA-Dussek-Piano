package com.dfdyz.dpiano.client;

import com.dfdyz.dpiano.DussekPiano;
import com.dfdyz.dpiano.client.audio.PianoSound;
import com.dfdyz.dpiano.client.screen.PianoRollScreen;
import com.dfdyz.dpiano.client.screen.SettingsPanel;
import com.dfdyz.dpiano.common.component.Tone;
import com.dfdyz.dpiano.registries.ModAttachments;
import com.dfdyz.dpiano.registries.ModComponents;
import com.dfdyz.dpiano.registries.ModInstruments;
import com.dfdyz.dpiano.registries.ModItems;
import com.lowdragmc.lowdraglib2.registry.RegistrationEnvironment;
import com.lowdragmc.lowdraglib2.registry.annotation.LDLRegisterClient;
import com.lowdragmc.lowdraglib2.uitest.*;
import com.sighs.apricityui.event.Event;
import com.sighs.apricityui.event.MouseEvent;
import com.sighs.apricityui.layout.Position;
import java.io.File;
import java.io.IOException;
import javax.sound.midi.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.NonNullList;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.CraftingInput;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;
import org.ywzj.midi.all.AllInstruments;
import org.ywzj.midi.client.resource.ClientAssetsManager;
import org.ywzj.midi.entity.InstrumentEntity;
import org.ywzj.midi.gui.screen.ClavichordScreen;
import org.ywzj.midi.storage.MidiFiles;
import org.ywzj.midi.util.MidiUtils;

@LDLRegisterClient(name = "grand_a", group = "dussek_piano", registry = UIScenario.REGISTRY,
        environment = RegistrationEnvironment.DEV_ONLY)
public class PianoScenario implements UIScenario {
    private final InstrumentEntity[] entities = new InstrumentEntity[2];
    private final PianoSound[] sounds = new PianoSound[2];
    private File midi;
    private long baseline;

    @Override public void configure(ScenarioOptions options) {
        options.requiresWorld(true).guiScale(3).defaultSettleMs(50).defaultTimeoutMs(12000);
    }

    static File score() {
        try {
            File file = File.createTempFile("grand-a", ".mid", MidiFiles.MID_PATH);
            file.deleteOnExit();
            Sequence sequence = new Sequence(Sequence.PPQ, 480);
            Track track = sequence.createTrack();
            var tempo = new javax.sound.midi.MetaMessage(81, new byte[]{9, 39, (byte) 192}, 3);
            track.add(new MidiEvent(tempo, 2400)); // 600000 us per beat
            int[] melody = {67, 70, 74, 77, 75, 74, 70, 65};
            for (int i = 0; i < 20; i++) {
                int key = melody[i % melody.length];
                track.add(new MidiEvent(new ShortMessage(0x90, key, 90), i * 240L));
                track.add(new MidiEvent(new ShortMessage(0x80, key, 64), i * 240L + 210));
                if (i % 4 == 0) {
                    int bass = 43 + i / 4;
                    for (int note : new int[]{bass, bass + 7}) {
                        track.add(new MidiEvent(new ShortMessage(0x91, note, 90), i * 240L));
                        track.add(new MidiEvent(new ShortMessage(0x81, note, 64), i * 240L + 890));
                    }
                }
            }
            MidiSystem.write(sequence, 0, file);
            return file;
        } catch (InvalidMidiDataException | IOException e) {
            throw new AssertionError(e);
        }
    }

    private void place(ScenarioBuilder s, int index, BlockPos floor) {
        placeGrand(s, floor, piano -> entities[index] = piano);
    }

    static void placeGrand(ScenarioBuilder s, BlockPos floor, java.util.function.Consumer<InstrumentEntity> placed) {
        s.setBlock(floor, Blocks.STONE).server("equip concert item", sc -> {
            var instrument = AllInstruments.fromId(ModInstruments.GRAND_A);
            sc.player().setItemInHand(InteractionHand.MAIN_HAND, AllInstruments.createCreativeTabStacks(instrument).getFirst());
        }).useBlock(floor).server("clear hand", sc -> sc.player().setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY))
                .waitUntil("D-274 structure loaded", ctx -> {
                    for (var entity : ctx.mc().level.entitiesForRendering()) {
                        if (entity instanceof InstrumentEntity piano && piano.blockPosition().equals(floor.above())
                                && ModInstruments.GRAND_A.equals(piano.getInstrumentId()) && !piano.getOBBs().isEmpty()) {
                            placed.accept(piano);
                            return true;
                        }
                    }
                    return false;
                });
    }

    private void open(ScenarioBuilder s, int index) {
        s.step("interact with grand", ctx -> ctx.mc().gameMode.interact(ctx.requirePlayer(), entities[index], InteractionHand.MAIN_HAND))
                .awaitScreen(ClavichordScreen.class)
                .waitUntil("dedicated engine ready", ctx -> {
                    sounds[index] = PianoClient.soundFor(entities[index]);
                    return sounds[index] != null && sounds[index].stream.ready;
                });
    }

    private void choose(ScenarioBuilder s, int index, Tone tone) {
        s.step("choose " + tone.label, ctx -> {
            var select = ctx.screenAs(ClavichordScreen.class).getLinkedDocument().getElementById("variant");
            int option = tone.ordinal() + 1;
            if (!tone.label.equals(select.getOptions().get(option).getTextContent())) throw new AssertionError(tone.label);
            select.setSelectedIndex(option);
            select.dispatchEvent(new Event(select, "change"));
        }).waitUntil("loaded " + tone.label, ctx -> sounds[index].stream.loadedTone() == tone);
    }

    static void seek(PianoRollScreen screen, int value) {
        var progress = screen.getLinkedDocument().getElementById("progress");
        progress.setValue(Integer.toString(value));
        progress.dispatchEvent(new Event(progress, "input"));
    }

    private boolean synced(PianoRollScreen screen, long onset, int key) {
        long elapsed = screen.audiblePosition() - onset;
        long attack = sounds[0].stream.outputAttackNanos(key);
        long audioElapsed = (System.nanoTime() - attack) / 1_000_000L;
        if (elapsed < 0 || elapsed > 160 || attack == 0 || Math.abs(elapsed - audioElapsed) > 55) return false;
        DussekPiano.LOGGER.info("Roll at {} ms, key {}, estimated offset {} ms", onset, key, elapsed - audioElapsed);
        return true;
    }

    private void panel(ScenarioBuilder s) {
        s.step("open settings", ctx -> {
                    var doc = ctx.screenAs(ClavichordScreen.class).getLinkedDocument();
                    doc.getElementById("sound-settings").click();
                    var room = doc.getElementById("dp-room");
                    room.setValue("25");
                    room.dispatchEvent(new Event(room, "input"));
                })
                .waitMs(400).screenshot("sound")
                .check("default hammer hardness", ctx -> sounds[0].stream.settings.tuning().hardness() == -3
                        && ctx.screenAs(ClavichordScreen.class).getLinkedDocument().getElementById("dp-hardness").getValueAsNumber() == -30)
                .check("localized settings help", ctx -> {
                    var doc = ctx.screenAs(ClavichordScreen.class).getLinkedDocument();
                    var targets = doc.querySelectorAll("[data-help]");
                    return targets.size() == 51 && targets.stream().allMatch(target -> {
                        var id = target.getAttribute("data-help");
                        if (id.equals("curve")) return !SettingsPanel.tr("help.touch_curve").startsWith("ui.")
                                && !SettingsPanel.tr("help.felt_curve").startsWith("ui.");
                        return !SettingsPanel.tr("help." + id).startsWith("ui.");
                    });
                })
                .step("hover room help", ctx -> ctx.screenAs(ClavichordScreen.class).getLinkedDocument()
                        .querySelector("[data-help=room]").setHover(true))
                .frames(3).screenshot("room-help")
                .check("room tooltip visible", ctx -> {
                    var tip = ctx.screenAs(ClavichordScreen.class).getLinkedDocument().getElementById("dp-tooltip");
                    return tip.getBoundingClientRect().height > 0 && tip.getTextContent().equals(SettingsPanel.tr("help.room"));
                })
                .step("leave room help", ctx -> ctx.screenAs(ClavichordScreen.class).getLinkedDocument()
                        .querySelector("[data-help=room]").setHover(false))
                .check("unity gain", ctx -> sounds[0].stream.settings.volume() == 0)
                .step("volume and pillow", ctx -> {
                    var doc = ctx.screenAs(ClavichordScreen.class).getLinkedDocument();
                    var volume = doc.getElementById("dp-volume");
                    volume.setValue("15");
                    volume.dispatchEvent(new Event(volume, "input"));
                    doc.getElementById("dp-mics").click();
                    var pillow = doc.getElementById("dp-pillow");
                    pillow.setValue("34");
                    pillow.dispatchEvent(new Event(pillow, "input"));
                }).frames(4).screenshot("mics")
                .step("tune piano", ctx -> {
                    var doc = ctx.screenAs(ClavichordScreen.class).getLinkedDocument();
                    doc.getElementById("dp-tuning").click();
                    var pitch = doc.getElementById("dp-pitch");
                    pitch.setValue("4420");
                    pitch.dispatchEvent(new Event(pitch, "input"));
                    var temperament = doc.getElementById("dp-temperament");
                    temperament.setSelectedIndex(3);
                    temperament.dispatchEvent(new Event(temperament, "change"));
                }).frames(4).screenshot("tuning")
                .step("change wear", ctx -> {
                    var doc = ctx.screenAs(ClavichordScreen.class).getLinkedDocument();
                    doc.getElementById("dp-wear").click();
                    var board = doc.getElementById("dp-board");
                    board.setValue("25");
                    board.dispatchEvent(new Event(board, "input"));
                }).frames(4).screenshot("wear")
                .step("edit touch", ctx -> {
                    var doc = ctx.screenAs(ClavichordScreen.class).getLinkedDocument();
                    doc.getElementById("dp-touch").click();
                    doc.getElementById("dp-restrike").click();
                    var input = doc.getElementById("dp-dynamics");
                    input.setValue("348");
                    input.dispatchEvent(new Event(input, "input"));
                }).waitMs(300);
        plot(s);
        s.screenshot("touch").step("edit felt", ctx -> ctx.screenAs(ClavichordScreen.class)
                .getLinkedDocument().getElementById("dp-felt").click()).waitMs(300);
        plot(s);
        s.screenshot("felt").waitUntil("felt applied", ctx -> {
                    var stream = sounds[0].stream;
                    return stream.loadedTuning != null && !stream.loadedTuning.felt().getFirst().isEmpty();
                }).step("view waterfall", ctx -> {
                    var doc = ctx.screenAs(ClavichordScreen.class).getLinkedDocument();
                    doc.getElementById("dp-close").click();
                    var select = doc.getElementById("midi");
                    select.setSelectedIndex(MidiFiles.getMids().indexOf(midi.toPath()) + 1);
                    select.dispatchEvent(new Event(select, "change"));
                    doc.getElementById("play").click();
                    doc.getElementById("waterfall").click();
                }).awaitScreen(PianoRollScreen.class).waitMs(700).screenshot("waterfall")
                .step("change fall speed", ctx -> {
                    var speed = ctx.screenAs(PianoRollScreen.class).getLinkedDocument().getElementById("speed");
                    speed.setValue("175");
                    speed.dispatchEvent(new Event(speed, "input"));
                }).frames(4).screenshot("faster")
                .check("fall speed adjusted", ctx -> ctx.screenAs(PianoRollScreen.class).getLinkedDocument()
                        .getElementById("factor").getTextContent().equals("1.75×"))
                .step("seek forward", ctx -> seek(ctx.screenAs(PianoRollScreen.class), 5600))
                .waitUntil("forward note after tempo change", ctx -> synced(ctx.screenAs(PianoRollScreen.class), 3400, 74))
                .waitUntil("next slower note", ctx -> synced(ctx.screenAs(PianoRollScreen.class), 3700, 70))
                .step("seek backward", ctx -> seek(ctx.screenAs(PianoRollScreen.class), 1000))
                .waitUntil("backward note before tempo change", ctx -> synced(ctx.screenAs(PianoRollScreen.class), 1000, 75))
                .waitUntil("next faster note", ctx -> synced(ctx.screenAs(PianoRollScreen.class), 1250, 74))
                .check("profile persisted", ctx -> {
                    var profile = entities[0].getData(ModAttachments.PROFILE);
                    var settings = profile.settings();
                    return profile.tone() == Tone.GRAND_E && settings.room() == 2.5 && settings.dynamics() == 34.8 && settings.curve().size() == 3
                            && settings.volume() == 1.5 && settings.tuning().regulation().pitch() == 442
                            && settings.tuning().regulation().temperament() == 3 && settings.tuning().regulation().pillow() == 34
                            && settings.tuning().wear().board() == 25 && settings.tuning().equals(sounds[0].stream.loadedTuning)
                            && settings.equals(sounds[0].stream.settings);
                }).step("return to piano", ctx -> ctx.screenAs(PianoRollScreen.class).onClose())
                .awaitScreen(ClavichordScreen.class).waitMs(300)
                .check("voice restored", ctx -> ctx.screenAs(ClavichordScreen.class).getLinkedDocument()
                        .getElementById("variant").getSelectedIndex() == 5);
    }

    private void transfer(ScenarioBuilder s) {
        s.server("reload entity NBT and equip blank card", sc -> {
            var piano = (InstrumentEntity) sc.level().getEntity(entities[0].getId());
            CompoundTag tag = new CompoundTag();
            piano.saveWithoutId(tag);
            var restored = new InstrumentEntity(sc.level(), ModInstruments.GRAND_A, "dussek_grand_a");
            restored.load(tag);
            if (!restored.getData(ModAttachments.PROFILE).equals(entities[0].getData(ModAttachments.PROFILE))) {
                throw new AssertionError("Entity settings lost on reload");
            }
            sc.player().setItemInHand(InteractionHand.MAIN_HAND, ModItems.PARAMETER_CARD.get().getDefaultInstance());
        }).waitUntil("blank card in hand", ctx -> ctx.requirePlayer().getMainHandItem().is(ModItems.PARAMETER_CARD.get()))
                .step("copy grand", ctx -> ctx.mc().gameMode.interact(ctx.requirePlayer(), entities[0], InteractionHand.MAIN_HAND))
                .waitUntil("card received full profile", ctx -> entities[0].getData(ModAttachments.PROFILE)
                        .equals(ctx.requirePlayer().getMainHandItem().get(ModComponents.CARD_DATA.get())))
                .check("copy did not open piano", ctx -> ctx.mc().screen == null)
                .server("reload card from NBT and equip lever", sc -> {
                    var registry = sc.level().registryAccess();
                    var saved = sc.player().getMainHandItem().save(registry);
                    var card = ItemStack.parse(registry, saved).orElseThrow();
                    sc.player().setItemInHand(InteractionHand.MAIN_HAND, ModItems.TUNING_TOOL.get().getDefaultInstance());
                    sc.player().setItemInHand(InteractionHand.OFF_HAND, card);
                }).waitUntil("lever and card equipped", ctx -> ctx.requirePlayer().getMainHandItem().is(ModItems.TUNING_TOOL.get())
                        && ctx.requirePlayer().getOffhandItem().has(ModComponents.CARD_DATA.get()))
                .check("tuning tool and saved card tooltips", ctx -> {
                    var player = ctx.requirePlayer();
                    var context = net.minecraft.world.item.Item.TooltipContext.of(player.level());
                    var flag = net.minecraft.world.item.TooltipFlag.NORMAL;
                    var card = player.getOffhandItem().getTooltipLines(context, player, flag);
                    var lever = player.getMainHandItem().getTooltipLines(context, player, flag);
                    return card.size() >= 5 && lever.size() >= 3 && card.stream().anyMatch(line -> line.getString().contains(Tone.GRAND_E.label));
                })
                .check("target initially distinct", ctx -> entities[1].getData(ModAttachments.PROFILE).tone() == Tone.GRAND_B)
                .step("apply card", ctx -> ctx.mc().gameMode.interact(ctx.requirePlayer(), entities[1], InteractionHand.MAIN_HAND))
                .waitUntil("second piano received full profile", ctx -> entities[0].getData(ModAttachments.PROFILE)
                        .equals(entities[1].getData(ModAttachments.PROFILE)))
                .check("card reusable", ctx -> ctx.mc().screen == null && ctx.requirePlayer().getOffhandItem().has(ModComponents.CARD_DATA.get()))
                .server("craft a blank card", sc -> {
                    var level = sc.level();
                    var recipes = level.getRecipeManager();
                    var grid = NonNullList.withSize(9, ItemStack.EMPTY);
                    var card = sc.player().getOffhandItem();
                    grid.set(8, card);
                    var input = CraftingInput.of(3, 3, grid);
                    var recipe = recipes.getRecipeFor(RecipeType.CRAFTING, input, level).orElseThrow().value();
                    var blank = recipe.assemble(input, level.registryAccess());
                    if (!blank.is(ModItems.PARAMETER_CARD.get()) || blank.getCount() != 1
                            || blank.has(ModComponents.CARD_DATA.get()) || !card.has(ModComponents.CARD_DATA.get())) {
                        throw new AssertionError("Expected a separate blank card");
                    }
                    grid.set(0, Items.DIRT.getDefaultInstance());
                    if (recipe.matches(CraftingInput.of(3, 3, grid), level)) throw new AssertionError("Extra ingredient accepted");
                    grid.set(0, ItemStack.EMPTY);
                    grid.set(8, blank);
                    if (recipe.matches(CraftingInput.of(3, 3, grid), level)) throw new AssertionError("Blank card accepted");
                    sc.player().setItemInHand(InteractionHand.OFF_HAND, blank);
                })
                .waitUntil("empty offhand card", ctx -> !ctx.requirePlayer().getOffhandItem().has(ModComponents.CARD_DATA.get()))
                .step("try empty card", ctx -> ctx.mc().gameMode.interact(ctx.requirePlayer(), entities[1], InteractionHand.MAIN_HAND))
                .frames(8).check("blank card cannot erase settings", ctx -> ctx.mc().screen == null
                        && entities[1].getData(ModAttachments.PROFILE).tone() == Tone.GRAND_E)
                .server("move cleared card to main hand", sc -> {
                    sc.player().setItemInHand(InteractionHand.MAIN_HAND, sc.player().getOffhandItem());
                    sc.player().setItemInHand(InteractionHand.OFF_HAND, ItemStack.EMPTY);
                }).waitUntil("cleared card ready", ctx -> ctx.requirePlayer().getMainHandItem().is(ModItems.PARAMETER_CARD.get()))
                .step("reuse cleared card", ctx -> ctx.mc().gameMode.interact(ctx.requirePlayer(), entities[0], InteractionHand.MAIN_HAND))
                .waitUntil("cleared card accepts profile", ctx -> entities[0].getData(ModAttachments.PROFILE)
                        .equals(ctx.requirePlayer().getMainHandItem().get(ModComponents.CARD_DATA.get())))
                .server("put tools away", sc -> {
                    sc.player().setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
                    sc.player().setItemInHand(InteractionHand.OFF_HAND, ItemStack.EMPTY);
                }).waitUntil("empty hand", ctx -> ctx.requirePlayer().getMainHandItem().isEmpty());
        open(s, 1);
        s.check("target engine uses card", ctx -> sounds[1].stream.loadedTone() == Tone.GRAND_E
                && sounds[1].stream.settings.equals(entities[0].getData(ModAttachments.PROFILE).settings()))
                .check("cached screen uses card", ctx -> ctx.screenAs(ClavichordScreen.class)
                        .getLinkedDocument().getElementById("variant").getSelectedIndex() == 5);
    }

    private void plot(ScenarioBuilder s) {
        s.step("add curve point", ctx -> {
            var doc = ctx.screenAs(ClavichordScreen.class).getLinkedDocument();
            var graph = doc.getElementById("dp-curve");
            var rect = graph.getBoundingClientRect();
            var pos = new Position(rect.left + rect.width * 0.53, rect.top + rect.height * 0.32);
            MouseEvent.dispatchToTarget(new MouseEvent("mousedown", pos, 0), doc, graph);
            MouseEvent.dispatchToTarget(new MouseEvent("mouseup", pos, 0), doc, graph);
        }).frames(5);
    }

    @Override public void define(ScenarioBuilder s) {
        s.server("prepare stage", sc -> {
            for (BlockPos pos : BlockPos.betweenClosed(4, 64, 3, 15, 64, 14)) {
                sc.level().setBlockAndUpdate(pos, Blocks.SPRUCE_PLANKS.defaultBlockState());
            }
        }).teleportPlayer(9.5, 65, 6.5, 0, 15)
                .check("concert model resolved", ctx -> ClientAssetsManager.INSTANCE.getInstrumentDisplay(ModInstruments.GRAND_A)
                        .orElseThrow().getModel() != null);
        place(s, 0, new BlockPos(7, 64, 8));
        place(s, 1, new BlockPos(11, 64, 8));
        s.server("open one lid", sc -> ((InstrumentEntity) sc.level().getEntity(entities[0].getId())).setSwitchableOn(true))
                .teleportPlayer(6.5, 65, 3.5, -31, 10).waitMs(1200).screenshot("grands")
                .teleportPlayer(9.5, 65, 6.5, 0, 15).frames(6)
                .step("add MIDI to concert library", ctx -> midi = score());
        open(s, 0);
        s.waitMs(6200).check("open keyboard retains one engine", ctx -> PianoClient.soundFor(entities[0]) == sounds[0])
                .keyDown(GLFW.GLFW_KEY_1).keyDown(GLFW.GLFW_KEY_5).keyUp(GLFW.GLFW_KEY_5).keyUp(GLFW.GLFW_KEY_1)
                .waitUntil("keyboard audible", ctx -> sounds[0].stream.audibleReads > 12)
                .screenshot("keyboard").waitUntil("keys released", ctx -> sounds[0].notes.isEmpty());
        s.screenshot("preview").step("rotate grand with right mouse", ctx -> {
            var document = ctx.screenAs(ClavichordScreen.class).getLinkedDocument();
            var area = document.getElementById("showcase");
            var rect = area.getBoundingClientRect();
            var start = new Position(rect.left + rect.width / 2, rect.top + rect.height / 2);
            var end = new Position(start.x - 106, start.y + 32);
            MouseEvent.dispatchToTarget(new MouseEvent("mousedown", start, 1), document, area);
            MouseEvent.dispatchToTarget(new MouseEvent("mousemove", end, 1), document, area);
            MouseEvent.dispatchToTarget(new MouseEvent("mouseup", end, 1), document, area);
        }).frames(5).screenshot("rotated");
        for (Tone tone : new Tone[]{Tone.GRAND_B, Tone.GRAND_C, Tone.GRAND_E, Tone.GRAND_A}) {
            choose(s, 0, tone);
            s.step("measure keyboard", ctx -> baseline = sounds[0].stream.audibleReads)
                    .keyDown(GLFW.GLFW_KEY_1).keyUp(GLFW.GLFW_KEY_1)
                    .waitUntil("audible " + tone.label, ctx -> sounds[0].stream.audibleReads > baseline + 12)
                    .check("key retains " + tone.label, ctx -> sounds[0].stream.loadedTone() == tone);
        }
        s.closeScreen();
        open(s, 1);
        choose(s, 1, Tone.GRAND_D);
        s.check("independent streams", ctx -> sounds[0].stream != sounds[1].stream && !sounds[0].stream.closed)
                .check("independent tones", ctx -> sounds[0].stream.loadedTone() == Tone.GRAND_A)
                .check("independent lids", ctx -> sounds[0].stream.loadedLidOpen && !sounds[1].stream.loadedLidOpen)
                .waitMs(500).screenshot("closed")
                .step("select .mid and press play in concert UI", ctx -> {
                    var document = ctx.screenAs(ClavichordScreen.class).getLinkedDocument();
                    var select = document.getElementById("midi");
                    int index = MidiFiles.getMids().indexOf(midi.toPath());
                    if (index < 0) throw new AssertionError("Missing MIDI");
                    select.setSelectedIndex(index + 1);
                    select.dispatchEvent(new Event(select, "change"));
                    document.getElementById("play").click();
                }).waitUntil("MIDI audible", ctx -> sounds[1].stream.audibleReads > 16)
                .check("MIDI retains Grand D", ctx -> sounds[1].stream.loadedTone() == Tone.GRAND_D)
                .server("open during MIDI", sc -> ((InstrumentEntity) sc.level().getEntity(entities[1].getId())).setSwitchableOn(true))
                .waitUntil("open lid adopted", ctx -> sounds[1].stream.loadedLidOpen)
                .server("close during MIDI", sc -> ((InstrumentEntity) sc.level().getEntity(entities[1].getId())).setSwitchableOn(false))
                .waitUntil("closed lid adopted", ctx -> !sounds[1].stream.loadedLidOpen)
                .check("other lid stays open", ctx -> sounds[0].stream.loadedLidOpen)
                .screenshot("steinway");
        choose(s, 1, Tone.GRAND_B);
        s.closeScreen()
                .server("remove first grand", sc -> sc.level().getEntity(entities[0].getId()).discard())
                .waitUntil("first engine released", ctx -> sounds[0].stream.terminated())
                .step("measure second grand", ctx -> baseline = sounds[1].stream.audibleReads)
                .waitUntil("second grand still audible", ctx -> sounds[1].stream.audibleReads > baseline + 32)
                .check("MIDI follows live switch", ctx -> sounds[1].stream.loadedTone() == Tone.GRAND_B)
                .setBlock(new BlockPos(51, 64, 8), Blocks.STONE)
                .teleportPlayer(51.5, 65, 8.5, 90, 0)
                .waitUntil("listener beyond 32 blocks", ctx -> ctx.requirePlayer().distanceTo(entities[1]) > 39)
                .step("measure distant notes", ctx -> baseline = sounds[1].lastInput)
                .waitUntil("new MIDI note at 40 blocks", ctx -> sounds[1].lastInput > baseline && !sounds[1].notes.isEmpty())
                .check("concert volume and attenuation", ctx -> {
                    var sound = sounds[1];
                    var listener = ctx.requirePlayer().position();
                    var virtual = new Vec3(sound.getX(), sound.getY(), sound.getZ());
                    return sound.isActive()
                            && Math.abs(sound.getVolume() - MidiUtils.velocityVolume(90)) < 0.0001f
                            && virtual.distanceTo(listener) < sound.getSound().getAttenuationDistance()
                            && virtual.distanceTo(listener.lerp(entities[1].position(), 1.0 / 3)) < 0.01;
                })
                .waitUntil("idle engine released", ctx -> sounds[1].stream.terminated())
                .check("final key released", ctx -> sounds[1].notes.isEmpty())
                .teleportPlayer(9.5, 65, 6.5, 0, 15).frames(10);
        place(s, 0, new BlockPos(7, 64, 8));
        open(s, 0);
        choose(s, 0, Tone.GRAND_E);
        s.step("MIDI device input", ctx -> {
                    try {
                        var receiver = ctx.screenAs(ClavichordScreen.class).receiver;
                        receiver.send(new ShortMessage(0x90, 48, 90), -1);
                    } catch (InvalidMidiDataException e) {
                        throw new AssertionError(e);
                    }
                }).waitUntil("device uses Grand E", ctx -> sounds[0].notes.containsKey(48)
                        && sounds[0].stream.loadedTone() == Tone.GRAND_E && sounds[0].stream.audibleReads > 12)
                .step("release device key", ctx -> {
                    ctx.screenAs(ClavichordScreen.class).receiver.stopNote(48);
                    baseline = sounds[0].stream.audibleReads;
                })
                .keyDown(GLFW.GLFW_KEY_Q).keyUp(GLFW.GLFW_KEY_Q)
                .waitUntil("placed piano audible", ctx -> {
                    var sound = PianoClient.soundFor(entities[0]);
                    return sound != null && sound.notes.containsKey(72) && sound.stream.audibleReads > baseline + 12;
                });
        panel(s);
        s.closeScreen();
        transfer(s);
        s.closeScreen()
                .teardown("remove test MIDI", ctx -> {
                    if (midi != null) midi.delete();
                    midi = null;
                    java.util.Arrays.fill(entities, null);
                    java.util.Arrays.fill(sounds, null);
                });
    }
}
