function onNoteOn(context) {
    if (context.getDistance() < 3) context.play()
    else context.stop(0)
}

function onNoteOff(context) {
    if (context.hasNotes()) onNoteOn(context)
    else context.stop(150)
}

function getModelPose(context) {
    var keys = context.getNotes()
    var pitch = ['c','cs','d','ds','e','f','fs','g','gs','a','as','b']
    var pose = createPoseBuilder()
    for (var i = 0; i < keys.length; i++) {
        var key = keys[i]
        if (key < 36 || key > 84) continue
        var name = pitch[key % 12] + (Math.floor(key / 12) - 1)
        pose.setRotation(name, 4, null, null)
    }
    return pose
}

function getPlayPose(context) {
    var keys = context.getNotes()
    var pose = createPoseBuilder()
    var left = 53, right = 67
    for (var i = 0; i < keys.length; i++) {
        if (keys[i] < 60) left = Math.max(36, keys[i])
        else right = Math.min(84, keys[i])
    }
    pose.setLeftArmRotation(-1.05, null, (left - 53) / 22)
    pose.setRightArmRotation(-1.05, null, (right - 67) / 22)
    return pose
}

function getHoldPose() { return createPoseBuilder() }
