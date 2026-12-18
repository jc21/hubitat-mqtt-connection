// Copyright (C) Kirk Rader 2019
// Modified 2026. See LICENSE.txt for licensing terms of this software.

metadata {
  definition (
    name: "MQTT Handler",
    namespace: "jc21",
    author: "Kirk Rader and Jamie Curnow",
    singleThreaded: true,
    importUrl: "https://raw.githubusercontent.com/jc21/hubitat-mqtt-connection/main/mqtt-handler-driver.groovy"
  ) {
    capability "Sensor"

    attribute "payload", "STRING"
    attribute "topic", "STRING"
    attribute "receivedTopic", "STRING"
    attribute "timestamp", "STRING"
  }

  preferences {
    input name: "jsonKey", type: "text", title: "JSON key", description: "Optional dotted key. Extracted value becomes the payload.", required: false
    input name: "minInterval", type: "number", title: "Minimum seconds between events", description: "Overrides the parent default after you save", required: false
    input name: "ignoreDuplicates", type: "bool", title: "Ignore duplicate payloads", required: false
  }
}

def installed() {}

def updated() {
  persist("jsonKey")
  persist("minInterval")
  persist("ignoreDuplicates")
}

def persist(String key) {
  def value = settings?."${key}"
  // Write "" for a cleared field so the parent falls back to its default instead of a stale value.
  device.updateDataValue(key, value == null ? "" : value.toString())
}
