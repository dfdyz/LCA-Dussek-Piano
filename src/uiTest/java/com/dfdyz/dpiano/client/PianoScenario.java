package com.dfdyz.dpiano.client;

import com.dfdyz.dpiano.DussekPiano;
import com.dfdyz.dpiano.audio.DussekSynth.Tone;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.KeyMapping;
import com.lowdragmc.lowdraglib2.registry.RegistrationEnvironment;
import com.lowdragmc.lowdraglib2.registry.annotation.LDLRegisterClient;
import com.lowdragmc.lowdraglib2.uitest.*;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;
import org.ywzj.midi.all.AllInstruments;
import org.ywzj.midi.client.resource.ClientAssetsManager;
import org.ywzj.midi.entity.InstrumentEntity;
import org.ywzj.midi.gui.screen.ClavichordScreen;
import org.ywzj.midi.storage.MidiFiles;
import org.ywzj.midi.util.MidiUtils;
import com.sighs.apricityui.event.Event;

import javax.sound.midi.*;
import java.io.File;
import java.io.IOException;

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

    private static File score() {
        try {
            File file = File.createTempFile("grand-a", ".mid", MidiFiles.MID_PATH);
            file.deleteOnExit();
            Sequence sequence = new Sequence(Sequence.PPQ, 480);
            Track track = sequence.createTrack();
            for (int i = 0; i < 20; i++) {
                track.add(new MidiEvent(new ShortMessage(0x90, 67, 90), i * 240L));
                track.add(new MidiEvent(new ShortMessage(0x80, 67, 64), i * 240L + 210));
            }
            MidiSystem.write(sequence, 0, file);
            return file;
        } catch (InvalidMidiDataException | IOException e) {
            throw new AssertionError(e);
        }
    }

    private void place(ScenarioBuilder s, int index, BlockPos floor) {
        s.setBlock(floor, Blocks.STONE).server("equip concert item", sc -> {
            var instrument = AllInstruments.fromId(DussekPiano.GRAND_A);
            sc.player().setItemInHand(InteractionHand.MAIN_HAND, AllInstruments.createCreativeTabStacks(instrument).getFirst());
        }).useBlock(floor).server("clear hand", sc -> sc.player().setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY))
                .waitUntil("D-274 structure loaded", ctx -> {
                    for (var entity : ctx.mc().level.entitiesForRendering()) {
                        if (entity instanceof InstrumentEntity piano && piano.blockPosition().equals(floor.above())
                                && DussekPiano.GRAND_A.equals(piano.getInstrumentId()) && !piano.getOBBs().isEmpty()) {
                            entities[index] = piano;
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

    @Override public void define(ScenarioBuilder s) {
        s.server("prepare stage", sc -> {
            for (BlockPos pos : BlockPos.betweenClosed(4, 64, 3, 15, 64, 14)) {
                sc.level().setBlockAndUpdate(pos, Blocks.SPRUCE_PLANKS.defaultBlockState());
            }
        }).teleportPlayer(9.5, 65, 6.5, 0, 15)
                .check("concert model resolved", ctx -> ClientAssetsManager.INSTANCE.getInstrumentDisplay(DussekPiano.GRAND_A)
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
                    return ctx.mc().getSoundManager().isActive(sound)
                            && Math.abs(sound.getVolume() - MidiUtils.velocityVolume(90)) < 0.0001f
                            && virtual.distanceTo(listener) < sound.getSound().getAttenuationDistance()
                            && virtual.distanceTo(listener.lerp(entities[1].position(), 1.0 / 3)) < 0.01;
                })
                .waitUntil("idle engine released", ctx -> sounds[1].stream.terminated())
                .check("final key released", ctx -> sounds[1].notes.isEmpty())
                .step("F8 shortcut", ctx -> KeyMapping.click(InputConstants.Type.KEYSYM.getOrCreate(GLFW.GLFW_KEY_F8)))
                .awaitScreen(ClavichordScreen.class)
                .step("personal stream", ctx -> sounds[0] = PianoClient.soundFor(ctx.requirePlayer()));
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
                .waitUntil("personal piano audible", ctx -> {
                    var sound = PianoClient.soundFor(ctx.requirePlayer());
                    return sound != null && sound.notes.containsKey(72) && sound.stream.audibleReads > baseline + 12;
                }).closeScreen()
                .teardown("remove test MIDI", ctx -> {
                    if (midi != null) midi.delete();
                    midi = null;
                    java.util.Arrays.fill(entities, null);
                    java.util.Arrays.fill(sounds, null);
                });
    }
}
