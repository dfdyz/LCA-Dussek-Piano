package com.dfdyz.dpiano.client;

import com.dfdyz.dpiano.DussekPiano;
import com.dfdyz.dpiano.client.audio.PianoSound;
import com.dfdyz.dpiano.client.screen.PianoRollScreen;
import com.dfdyz.dpiano.client.screen.surge.SurgeEditorScreen;
import com.dfdyz.dpiano.common.midi.SurgeReceiver;
import com.dfdyz.dpiano.registries.ModAttachments;
import com.dfdyz.dpiano.registries.ModComponents;
import com.dfdyz.dpiano.registries.ModInstruments;
import com.dfdyz.dpiano.registries.ModItems;
import com.lowdragmc.lowdraglib2.registry.RegistrationEnvironment;
import com.lowdragmc.lowdraglib2.registry.annotation.LDLRegisterClient;
import com.lowdragmc.lowdraglib2.uitest.*;
import com.sighs.apricityui.event.Event;
import javax.sound.midi.InvalidMidiDataException;
import javax.sound.midi.ShortMessage;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import org.lwjgl.glfw.GLFW;
import org.ywzj.midi.all.AllInstruments;
import org.ywzj.midi.entity.InstrumentEntity;
import org.ywzj.midi.gui.screen.ClavichordScreen;
import org.ywzj.midi.storage.MidiFiles;

@LDLRegisterClient(name = "surge_xt", group = "dussek_piano", registry = UIScenario.REGISTRY,
        environment = RegistrationEnvironment.DEV_ONLY)
public class SurgeScenario implements UIScenario {
    private InstrumentEntity entity;
    private InstrumentEntity grand;
    private PianoSound sound;
    private SurgeReceiver receiver;
    private boolean hideGui;
    private long attack;
    private java.io.File score;

    @Override public void configure(ScenarioOptions options) {
        options.requiresWorld(true).guiScale(2).defaultSettleMs(50).defaultTimeoutMs(15000);
    }

    private void midi(int status, int key, int value) {
        try {
            receiver.send(new ShortMessage(status, key, value), -1);
        } catch (InvalidMidiDataException e) {
            throw new AssertionError(e);
        }
    }

    private static void modulator(SurgeEditorScreen screen, String name) {
        var select = screen.getLinkedDocument().getElementById("lfo-preset");
        var options = select.getOptions();
        for (int i = 1; i < options.size(); i++) {
            if (options.get(i).getTextContent().contains(name)) {
                select.setSelectedIndex(i);
                select.dispatchEvent(new Event(select, "change"));
                return;
            }
        }
        throw new AssertionError(name);
    }

    @Override public void define(ScenarioBuilder s) {
        var floor = new BlockPos(9, 64, 9);
        s.server("stage", sc -> {
            for (var p : BlockPos.betweenClosed(4, 64, 3, 15, 64, 14)) sc.level().setBlockAndUpdate(p, Blocks.SPRUCE_PLANKS.defaultBlockState());
        }).teleportPlayer(9.5, 65, 6.5, 0, 15)
          .server("equip Surge", sc -> sc.player().setItemInHand(InteractionHand.MAIN_HAND,
                  AllInstruments.createCreativeTabStacks(AllInstruments.fromId(ModInstruments.SURGE)).getFirst()))
          .step("show HUD", ctx -> {
              hideGui = ctx.mc().options.hideGui;
              ctx.mc().options.hideGui = false;
          }).waitMs(850).screenshot("surge-hand")
          .step("third person", ctx -> ctx.mc().options.setCameraType(net.minecraft.client.CameraType.THIRD_PERSON_FRONT))
          .waitMs(400).screenshot("surge-third-person")
          .step("first person", ctx -> {
              ctx.mc().options.setCameraType(net.minecraft.client.CameraType.FIRST_PERSON);
              ctx.mc().options.hideGui = hideGui;
          })
          .useBlock(floor).server("unequip", sc -> sc.player().setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY))
          .waitUntil("Surge structure", ctx -> {
              for (var e : ctx.mc().level.entitiesForRendering()) {
                  if (e instanceof InstrumentEntity inst && ModInstruments.SURGE.equals(inst.getInstrumentId()) && !inst.getOBBs().isEmpty()) {
                      entity = inst;
                      return true;
                  }
              }
              return false;
          }).waitMs(800).screenshot("synth")
          .step("open", ctx -> {
              score = PianoScenario.score();
              ctx.mc().gameMode.interact(ctx.requirePlayer(), entity, InteractionHand.MAIN_HAND);
          })
          .awaitScreen(ClavichordScreen.class)
          .waitUntil("Surge ready", ctx -> {
              sound = PianoClient.soundFor(entity);
              return sound != null && sound.stream.ready;
          }).waitMs(1000).step("overlapping channels", ctx -> {
              receiver = (SurgeReceiver) ctx.screenAs(ClavichordScreen.class).receiver;
              attack = System.nanoTime();
              midi(0x90, 60, 100);
              midi(0x93, 60, 92);
              midi(0xb3, 64, 127);
              midi(0xe3, 64, 80);
              midi(0xa3, 60, 77);
          }).waitUntil("OpenAL PCM", ctx -> sound.stream.audibleReads > 10)
          .step("release first", ctx -> {
              DussekPiano.LOGGER.info("Surge queued latency {} ms, underruns {}", (sound.stream.outputAttackNanos(60) - attack) / 1e6, sound.stream.underruns);
              midi(0x80, 60, 0);
          }).check("channel 3 still down", ctx -> receiver.getPlayedNotes().contains(60)).screenshot("surge-keyboard")
          .step("release and edit", ctx -> {
              midi(0x83, 60, 0);
              midi(0xb3, 64, 0);
              ctx.screenAs(ClavichordScreen.class).getLinkedDocument().getElementById("surge-editor").click();
          }).awaitScreen(SurgeEditorScreen.class)
          .waitUntil("766 slots", ctx -> sound.surge.controller.snapshot().parameters().size() == 766)
          .waitMs(400).screenshot("surge-editor")
          .step("focus and zoom", ctx -> {
              var screen = ctx.screenAs(SurgeEditorScreen.class);
              var doc = screen.getLinkedDocument();
              doc.getElementById("patch-query").focus();
              screen.keyPressed(GLFW.GLFW_KEY_Z, 0, 0);
              com.sighs.apricityui.render.Operation.onCharTyped('z');
              if (screen.keyReleased(GLFW.GLFW_KEY_Z, 0, 0)) throw new AssertionError("Search also played Z");
          }).check("typing in search", ctx -> ctx.screenAs(SurgeEditorScreen.class).getLinkedDocument()
                  .getElementById("patch-query").getValue().equals("z"))
          .step("clear search", ctx -> {
              var doc = ctx.screenAs(SurgeEditorScreen.class).getLinkedDocument();
              var query = doc.getElementById("patch-query");
              query.setValue("");
              query.dispatchEvent(new Event(query, "input"));
              doc.clearFocus();
              doc.getElementById("zoom-out").click();
          }).waitMs(300).screenshot("zoomed")
          .step("range", ctx -> {
              ctx.screenAs(SurgeEditorScreen.class).getLinkedDocument().getElementById("zoom-in").click();
              for (int key : new int[]{0, 60, 101, 127}) midi(0x9f, key, 100);
          }).waitUntil("held range", ctx -> receiver.getPlayedNotes().containsAll(java.util.Set.of(0, 60, 101, 127)))
          .step("switch", ctx -> ctx.screenAs(SurgeEditorScreen.class).getLinkedDocument().getElementById("next-preset").click())
          .waitUntil("preset synced", ctx -> entity.getData(ModAttachments.SURGE_PROFILE).revision() > 0
                  && sound.surge.controller.snapshot().presetId().equals(entity.getData(ModAttachments.SURGE_PROFILE).patchId())
                  && sound.surge.controller.snapshot().parameters().size() == 766)
          .check("still held across patch switch", ctx -> receiver.getPlayedNotes().size() == 4 && sound.isActive())
          .step("edit volume", ctx -> {
              for (int key : new int[]{0, 60, 101, 127}) midi(0x9f, key, 0);
              sound.surge.controller.setParameter(sound.surge.controller.snapshot().generation(), 4, 0.42f);
          })
          .waitUntil("server and native readback", ctx -> !entity.getData(ModAttachments.SURGE_PROFILE).edits().isEmpty()
                  && Math.abs(sound.surge.controller.snapshot().parameters().get(4).value() - 0.42f) < 0.001f);
        for (int group : new int[]{0, 1, 2, 3, 4, 5, 6, 7, 8, 9}) {
            s.step("module " + group, ctx -> ctx.screenAs(SurgeEditorScreen.class).getLinkedDocument()
                    .querySelector("[data-group=" + group + "]").click()).waitMs(300).screenshot("module-" + group);
        }
        s.server("world instance persisted", sc -> {
            var root = com.dfdyz.dpiano.common.storage.ProfileFiles.root(sc.level().getServer());
            var file = com.dfdyz.dpiano.common.storage.ProfileFiles.path(root, entity.getUUID(), true);
            try {
                var profile = (com.dfdyz.dpiano.common.component.SurgeProfile) com.dfdyz.dpiano.common.storage.ProfileFiles.read(file, true);
                if (profile.edits().isEmpty()) throw new AssertionError("Missing entity edits");
            } catch (java.io.IOException e) { throw new AssertionError(e); }
        }).step("monitor", ctx -> ctx.screenAs(SurgeEditorScreen.class).getLinkedDocument().getElementById("stereo").click())
          .waitMs(500).check("stereo output", ctx -> sound.isActive() && sound.surge.stereo)
          .step("back", ctx -> ctx.screenAs(SurgeEditorScreen.class).onClose()).awaitScreen(ClavichordScreen.class)
          .waitMs(400).check("world output", ctx -> sound.isActive() && !sound.surge.stereo)
          .step("strike", ctx -> ctx.screenAs(ClavichordScreen.class).keyPressed(GLFW.GLFW_KEY_1, 0, 0))
          .waitMs(450).step("retrigger", ctx -> ctx.screenAs(ClavichordScreen.class).keyPressed(GLFW.GLFW_KEY_1, 0, 0))
          .waitMs(460).check("older release ignored", ctx -> receiver.getPlayedNotes().size() == 1)
          .waitUntil("newer release", ctx -> receiver.getPlayedNotes().isEmpty())
          .step("reopen editor", ctx -> ctx.screenAs(ClavichordScreen.class).getLinkedDocument().getElementById("surge-editor").click())
          .awaitScreen(SurgeEditorScreen.class).waitMs(300)
          .check("value persisted", ctx -> Math.abs(sound.surge.controller.snapshot().parameters().get(4).value() - 0.42f) < 0.001f)
          .step("keyboard", ctx -> ctx.screenAs(SurgeEditorScreen.class).onClose()).awaitScreen(ClavichordScreen.class)
          .step("play file", ctx -> {
              var doc = ctx.screenAs(ClavichordScreen.class).getLinkedDocument();
              var select = doc.getElementById("midi");
              select.setSelectedIndex(MidiFiles.getMids().indexOf(score.toPath()) + 1);
              select.dispatchEvent(new Event(select, "change"));
              doc.getElementById("play").click();
              doc.getElementById("waterfall").click();
          }).awaitScreen(PianoRollScreen.class).waitMs(600).screenshot("roll")
          .step("seek", ctx -> PianoScenario.seek(ctx.screenAs(PianoRollScreen.class), 5600))
          .waitUntil("MIDI tempo change", ctx -> sound.surge.transport != null && sound.surge.transport.playing()
                  && sound.surge.transport.bpm() == 100 && sound.surge.transport.ppq() >= 5)
          .step("rewind", ctx -> PianoScenario.seek(ctx.screenAs(PianoRollScreen.class), 1000))
          .waitUntil("MIDI tempo restored", ctx -> sound.surge.transport.playing() && sound.surge.transport.bpm() == 120)
          .step("leave roll", ctx -> ctx.screenAs(PianoRollScreen.class).onClose()).awaitScreen(ClavichordScreen.class)
          .closeScreen().server("blank card", sc -> sc.player().setItemInHand(InteractionHand.MAIN_HAND,
                  ModItems.PARAMETER_CARD.get().getDefaultInstance()))
          .waitUntil("card equipped", ctx -> ctx.requirePlayer().getMainHandItem().is(ModItems.PARAMETER_CARD.get()))
          .step("copy", ctx -> ctx.mc().gameMode.interact(ctx.requirePlayer(), entity, InteractionHand.MAIN_HAND))
          .waitUntil("profile copied", ctx -> entity.getData(ModAttachments.SURGE_PROFILE)
                  .equals(ctx.requirePlayer().getMainHandItem().get(ModComponents.SURGE_CARD.get())))
          .server("restore from card", sc -> {
              var registry = sc.level().registryAccess();
              var saved = sc.player().getMainHandItem().save(registry);
              sc.player().setItemInHand(InteractionHand.OFF_HAND, ItemStack.parse(registry, saved).orElseThrow());
              sc.player().setItemInHand(InteractionHand.MAIN_HAND, ModItems.TUNING_TOOL.get().getDefaultInstance());
              sc.level().getEntity(entity.getId()).setData(ModAttachments.SURGE_PROFILE, com.dfdyz.dpiano.common.component.SurgeProfile.DEFAULT);
          }).waitUntil("reset", ctx -> entity.getData(ModAttachments.SURGE_PROFILE).revision() == 0
                  && ctx.requirePlayer().getOffhandItem().has(ModComponents.SURGE_CARD.get()))
          .step("apply", ctx -> ctx.mc().gameMode.interact(ctx.requirePlayer(), entity, InteractionHand.MAIN_HAND))
          .waitUntil("restored", ctx -> !entity.getData(ModAttachments.SURGE_PROFILE).edits().isEmpty())
          .server("empty hand", sc -> sc.player().setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY))
          .waitUntil("ready to reopen", ctx -> ctx.requirePlayer().getMainHandItem().isEmpty())
          .step("open restored instrument", ctx -> ctx.mc().gameMode.interact(ctx.requirePlayer(), entity, InteractionHand.MAIN_HAND))
          .awaitScreen(ClavichordScreen.class)
          .step("open restored editor", ctx -> ctx.screenAs(ClavichordScreen.class).getLinkedDocument().getElementById("surge-editor").click())
          .awaitScreen(SurgeEditorScreen.class).waitMs(400)
          .step("select LFO", ctx -> ctx.screenAs(SurgeEditorScreen.class).getLinkedDocument().querySelector("[data-group=6]").click())
          .waitMs(400).step("context", ctx -> ctx.screenAs(SurgeEditorScreen.class).keyPressed(GLFW.GLFW_KEY_MENU, 0, 0))
          .waitMs(200).screenshot("parameter-menu")
          .step("select MSEG", ctx -> {
              var screen = ctx.screenAs(SurgeEditorScreen.class);
              screen.keyPressed(GLFW.GLFW_KEY_ESCAPE, 0, 0);
              modulator(screen, "7 Segments 1");
          }).waitUntil("local MSEG", ctx -> sound.surge.controller.local())
          .waitMs(500).screenshot("mseg")
          .step("select Formula", ctx -> modulator(ctx.screenAs(SurgeEditorScreen.class), "Stepped Sine"))
          .waitUntil("script readback", ctx -> !ctx.screenAs(SurgeEditorScreen.class).getLinkedDocument().getElementById("code").getValue().isBlank())
          .step("compile", ctx -> ctx.screenAs(SurgeEditorScreen.class).getLinkedDocument().getElementById("run").click())
          .waitMs(350).screenshot("formula")
          .step("rapid switches", ctx -> {
              for (int i = 10; i < 13; i++) sound.surge.controller.loadPatch(com.dfdyz.dpiano.common.component.SurgeProfile.factoryIds().get(i));
          }).waitUntil("last switch wins", ctx -> sound.surge.controller.snapshot().presetId().equals(com.dfdyz.dpiano.common.component.SurgeProfile.factoryIds().get(12)))
          .step("leave editor", ctx -> ctx.screenAs(SurgeEditorScreen.class).onClose()).awaitScreen(ClavichordScreen.class)
          .closeScreen().step("device reload", ctx -> ctx.mc().getSoundManager().reload())
          .waitUntil("previous worker released", ctx -> sound.stream.terminated() && PianoClient.soundFor(entity) == null)
          .step("start after reload", ctx -> {
              score.delete();
              midi(0x90, 60, 100);
          }).waitUntil("new worker playing", ctx -> {
              sound = PianoClient.soundFor(entity);
              return sound != null && sound.stream.audibleReads > 1;
          });
        PianoScenario.placeGrand(s, new BlockPos(12, 64, 8), piano -> grand = piano);
        s.step("open grand", ctx -> ctx.mc().gameMode.interact(ctx.requirePlayer(), grand, InteractionHand.MAIN_HAND))
          .awaitScreen(ClavichordScreen.class)
          .waitUntil("both workers", ctx -> PianoClient.soundFor(grand) != null && PianoClient.soundFor(grand).stream.ready)
          .step("duet", ctx -> {
              midi(0x90, 62, 100);
              ctx.screenAs(ClavichordScreen.class).receiver.playNote(0, 101, 100, 0);
          }).waitUntil("F8 and synth", ctx -> PianoClient.soundFor(grand).stream.audibleReads > 0
                  && sound.isActive() && sound.stream.outputAttackNanos(62) > 0)
          .step("release", ctx -> {
              ctx.screenAs(ClavichordScreen.class).receiver.stopNote(101);
              midi(0x80, 60, 0);
              midi(0x80, 62, 0);
          }).closeScreen().server("remove instruments", sc -> {
              sc.level().getEntity(entity.getId()).discard();
              sc.level().getEntity(grand.getId()).discard();
          })
          .waitUntil("released", ctx -> sound.stream.terminated());
    }
}
