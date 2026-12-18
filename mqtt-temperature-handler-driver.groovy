// Copyright (C) Kirk Rader 2019
// Modified 2026. See LICENSE.txt for licensing terms of this software.

metadata {
  definition (
    name: "MQTT Temperature Handler",
    namespace: "jc21",
    author: "Kirk Rader and Jamie Curnow",
    singleThreaded: true,
    importUrl: "https://raw.githubusercontent.com/jc21/hubitat-mqtt-connection/main/mqtt-temperature-handler-driver.groovy"
  ) {
    capability "Sensor"
    capability "Temperature Measurement"

    attribute "payload", "STRING"
    attribute "topic", "STRING"
    attribute "receivedTopic", "STRING"
    attribute "timestamp", "STRING"
  }

  preferences {
    input name: "tempUnit", type: "enum", title: "Unit", options: ["F", "C"], required: false
    input name: "jsonKey", type: "text", title: "JSON key", description: "Optional dotted key extracted before parsing a number", required: false
    input name: "minInterval", type: "number", title: "Minimum seconds between events", required: false
    input name: "ignoreDuplicates", type: "bool", title: "Ignore duplicate payloads", required: false
  }
}

def installed() {}

def updated() {
  persist("tempUnit")
  persist("jsonKey")
  persist("minInterval")
  persist("ignoreDuplicates")
}

def persist(String key) {
  def value = settings?."${key}"
  // Write "" for a cleared field so the parent falls back to its default instead of a stale value.
  device.updateDataValue(key, value == null ? "" : value.toString())
}
