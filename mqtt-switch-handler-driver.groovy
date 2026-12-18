// Copyright (C) Kirk Rader 2019
// Modified 2026. See LICENSE.txt for licensing terms of this software.

metadata {
  definition (
    name: "MQTT Switch Handler",
    namespace: "jc21",
    author: "Kirk Rader and Jamie Curnow",
    singleThreaded: true,
    importUrl: "https://raw.githubusercontent.com/jc21/hubitat-mqtt-connection/main/mqtt-switch-handler-driver.groovy"
  ) {
    capability "Sensor"
    capability "Actuator"
    capability "Switch"

    attribute "payload", "STRING"
    attribute "topic", "STRING"
    attribute "receivedTopic", "STRING"
    attribute "timestamp", "STRING"
  }

  preferences {
    input name: "commandTopic", type: "text", title: "Command topic", description: "Published by on and off. Blank keeps the switch local.", required: false
    input name: "onValue", type: "text", title: "ON values", description: "Comma-separated. The first value is published.", defaultValue: "on,ON,true,1,yes", required: false
    input name: "offValue", type: "text", title: "OFF values", description: "Comma-separated. The first value is published.", defaultValue: "off,OFF,false,0,no", required: false
    input name: "jsonKey", type: "text", title: "JSON key", description: "Optional dotted key extracted before matching", required: false
    input name: "minInterval", type: "number", title: "Minimum seconds between events", required: false
    input name: "ignoreDuplicates", type: "bool", title: "Ignore duplicate payloads", required: false
  }
}

def installed() {}

def updated() {
  persist("commandTopic")
  persist("onValue")
  persist("offValue")
  persist("jsonKey")
  persist("minInterval")
  persist("ignoreDuplicates")
}

def on() { invokeParent("on") }

def off() { invokeParent("off") }

def invokeParent(String commandName) {
  if (!parent) {
    log.warn "${device.displayName} must be created by MQTT Connection"
    return
  }
  parent.handlerCommand(device.deviceNetworkId, commandName)
}

def persist(String key) {
  def value = settings?."${key}"
  // Write "" for a cleared field so the parent falls back to its default instead of a stale value.
  device.updateDataValue(key, value == null ? "" : value.toString())
}
