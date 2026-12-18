// Copyright (C) Kirk Rader 2019
// Modified 2026. See LICENSE.txt for licensing terms of this software.

import groovy.transform.Field
import java.util.concurrent.ConcurrentHashMap

// In-memory per-handler throttle and duplicate state, keyed by child device network id.
// Lost on hub reboot, which only means the first message after boot is never throttled.
@Field static ConcurrentHashMap lastValues = new ConcurrentHashMap()
@Field static ConcurrentHashMap lastEventTimes = new ConcurrentHashMap()

metadata {
  definition (
    name: "MQTT Connection",
    namespace: "jc21",
    author: "Kirk Rader and Jamie Curnow",
    singleThreaded: true,
    importUrl: "https://raw.githubusercontent.com/jc21/hubitat-mqtt-connection/main/mqtt-connection-driver.groovy"
  ) {
    capability "Initialize"
    capability "Refresh"
    capability "Actuator"

    command "publish", [
      [name: "topic", type: "STRING"],
      [name: "payload", type: "STRING"],
      [name: "qos", type: "INTEGER"],
      [name: "retain", type: "STRING"]
    ]

    command "addHandler", [
      [name: "name", type: "STRING"],
      [name: "topic", type: "STRING"],
      [name: "qos", type: "INTEGER"],
      [name: "type", type: "STRING"]
    ]

    command "deleteHandler", [
      [name: "name or device network id", type: "STRING"]
    ]

    command "replaceTopic", [
      [name: "topic", type: "STRING"],
      [name: "qos", type: "INTEGER"],
      [name: "name or device network id", type: "STRING"]
    ]

    command "connect"
    command "disconnect"
    command "reconnect"

    attribute "connection", "STRING"
  }

  preferences {
    input name: "broker", type: "text", title: "Broker URL", description: "tcp://host:1883 or ssl://host:8883", required: true
    input name: "clientId", type: "text", title: "Client Id", description: "Generated once if blank. Some brokers allow at most 23 characters.", required: false
    input name: "username", type: "text", title: "Username", description: "Required by Mosquitto 2.x unless anonymous access is enabled", required: false
    input name: "password", type: "password", title: "Password", description: "Stored in plain text on the hub", required: false
    input name: "useLwt", type: "bool", title: "Publish last will and birth", defaultValue: true
    input name: "lwtTopic", type: "text", title: "LWT topic", defaultValue: "hubitat/lwt", required: false
    input name: "lwtMessage", type: "text", title: "LWT message", defaultValue: "disconnected", required: false
    input name: "lwtQos", type: "number", title: "LWT QoS", description: "0, 1, or 2. Use 0 or 1 unless the broker supports QoS 2.", defaultValue: 0, required: false
    input name: "lwtRetain", type: "bool", title: "Retain LWT", defaultValue: true
    input name: "birthTopic", type: "text", title: "Birth topic", description: "Blank uses the LWT topic", required: false
    input name: "birthMessage", type: "text", title: "Birth message", description: "Blank disables the birth message", defaultValue: "connected", required: false
    input name: "birthRetain", type: "bool", title: "Retain birth", defaultValue: true
    input name: "cleanSession", type: "bool", title: "Clean session", defaultValue: true
    input name: "tlsVersion", type: "enum", title: "TLS version", options: ["1.2", "1.1"], defaultValue: "1.2", required: false
    input name: "ignoreSSLIssues", type: "bool", title: "Ignore SSL certificate errors", defaultValue: false
    input name: "caCertificate", type: "textarea", title: "CA certificate (PEM)", required: false
    input name: "clientCertificate", type: "textarea", title: "Client certificate (PEM)", required: false
    input name: "privateKey", type: "textarea", title: "Client private key (PEM)", description: "Stored in plain text on the hub", required: false
    input name: "defaultQos", type: "number", title: "Default handler QoS", description: "0 or 1. QoS 2 is rejected by many brokers.", defaultValue: 1, required: false
    input name: "defaultMinInterval", type: "number", title: "Default minimum seconds between events", defaultValue: 0, required: false
    input name: "ignoreDuplicates", type: "bool", title: "Ignore duplicate payloads", defaultValue: false
    input name: "logEnable", type: "bool", title: "Enable debug logging", description: "Turns off after 30 minutes", defaultValue: false
    input name: "txtEnable", type: "bool", title: "Enable description text logging", defaultValue: true
  }
}

def installed() {
  ensureClientId(true)
  sendEvent(name: "connection", value: "disconnected", descriptionText: "${device.displayName} disconnected")
  if (settings?.broker?.trim()) initialize()
}

def updated() {
  log.info "debug logging is ${asBool(settings?.logEnable, false)}"
  unschedule()
  state.remove("reconnectAt")
  state.remove("updating")
  initialize()
}

def initialize() {
  if (asBool(settings?.logEnable, false)) runIn(1800, "logsOff")
  runEvery5Minutes("watchdog")
  migrateHandlers()
  warnOrphanChildren()
  def fingerprint = connectionFingerprint()
  if (state.connectionFingerprint == fingerprint && mqttConnected()) {
    logDebug("connection settings unchanged")
    return
  }
  state.connectionFingerprint = fingerprint
  if (state.reconnect == false) {
    log.info "disconnected by the disconnect command; run connect to reconnect"
    return
  }
  reconnect()
}

def refresh() {
  reconnect()
}

def logsOff() {
  log.warn "debug logging disabled"
  device.updateSetting("logEnable", [value: "false", type: "bool"])
}

def connect() {
  state.reconnect = true
  state.retryDelay = 10
  cancelReconnect()
  if (mqttConnected()) {
    onConnected()
    return
  }
  openSocket()
}

def disconnect() {
  state.reconnect = false
  cancelReconnect()
  if (mqttConnected()) {
    publishOffline()
    try {
      interfaces.mqtt.disconnect()
    } catch (e) {
      log.error "error disconnecting: ${e.message}"
    }
  }
  sendEvent(name: "connection", value: "disconnected", isStateChange: true, descriptionText: "${device.displayName} disconnected")
}

def reconnect() {
  state.reconnect = true
  state.retryDelay = 10
  forceReconnect()
}

def scheduledReconnect() {
  state.remove("reconnectAt")
  if (state.reconnect == false) return
  // A stale error status can arrive after a newer connection succeeded; keep the good connection.
  if (mqttConnected()) {
    onConnected()
    return
  }
  forceReconnect()
}

// Catches a connection that drops without Hubitat sending an error status.
def watchdog() {
  if (state.reconnect == false || mqttConnected()) return
  if (device.currentValue("connection") != "connected") return
  log.warn "connection dropped without a status message"
  sendEvent(name: "connection", value: "disconnected", isStateChange: true, descriptionText: "${device.displayName} disconnected")
  scheduleReconnect()
}

def uninstalled() {
  state.reconnect = false
  unschedule()
  try {
    if (mqttConnected()) {
      publishOffline()
      interfaces.mqtt.disconnect()
    }
  } catch (e) {
  }
}

def publish(topic, payload) {
  publish(topic, payload, null, null)
}

def publish(topic, payload, qos, retained) {
  def destination = topic?.toString()?.trim()
  if (!destination) {
    log.error "publish requires a topic"
    return false
  }
  def body = payload == null ? "" : payload.toString()
  def q = clampQos(qos, 1)
  def retain = toRetainFlag(retained)
  if (!mqttConnected()) {
    log.warn "publish skipped, not connected"
    return false
  }
  try {
    interfaces.mqtt.publish(destination, body, q as int, retain)
    logDebug("published to ${destination} qos=${q} retain=${retain}")
    return true
  } catch (e) {
    log.error "error publishing to ${destination}: ${e.message}"
    return false
  }
}

def addHandler(name, topic, qos) {
  addHandler(name, topic, qos, "generic")
}

def addHandler(name, topic, qos, type) {
  def handlerName = name?.toString()?.trim()
  def filter = topic?.toString()?.trim()
  if (!handlerName || !filter) {
    log.error "addHandler requires a name and a topic"
    return
  }
  if (findChild(handlerName, false)) {
    log.error "a handler named ${handlerName} already exists"
    return
  }
  def handlerType = normalizeType(type)
  def driverName = driverNameFor(handlerType)
  def id = UUID.randomUUID().toString().replace("-", "")
  def q = clampQos(qos, clampQos(settings?.defaultQos, 1))
  def child
  try {
    child = addChildDevice("jc21", driverName, id, [isComponent: true, name: handlerName, label: handlerName])
  } catch (e) {
    log.error "could not create ${driverName}. Install that driver, then try again. ${e.message}"
    return
  }
  if (!child) {
    log.error "could not create ${driverName}"
    return
  }
  child.updateDataValue("topic", filter)
  child.updateDataValue("qos", q.toString())
  child.updateDataValue("handlerType", handlerType)
  child.sendEvent(name: "topic", value: filter, descriptionText: "${handlerName} subscribed to ${filter}")
  if (mqttConnected()) subscribeFilter(filter, q)
  log.info "added ${driverName} ${handlerName} on ${filter}"
  return id
}

def deleteHandler(nameOrId) {
  def child = findChild(nameOrId, true)
  if (!child) return
  def filter = child.getDataValue("topic")
  def id = child.deviceNetworkId
  deleteChildDevice(id)
  lastValues.remove(id)
  lastEventTimes.remove(id)
  if (filter) dropSubscriptionIfUnused(filter)
  log.info "deleted handler ${nameOrId}"
}

def replaceTopic(topic, qos, nameOrId) {
  def child = findChild(nameOrId, true)
  if (!child) return
  def filter = topic?.toString()?.trim()
  if (!filter) {
    log.error "replaceTopic requires a topic"
    return
  }
  def old = child.getDataValue("topic")
  def q = clampQos(qos, clampQos(settings?.defaultQos, 1))
  child.updateDataValue("topic", filter)
  child.updateDataValue("qos", q.toString())
  child.sendEvent(name: "topic", value: filter, descriptionText: "${child.displayName} topic is ${filter}")
  if (old && old != filter) dropSubscriptionIfUnused(old)
  if (mqttConnected()) subscribeFilter(filter, q)
}

def mqttClientStatus(String message) {
  def text = message ?: ""
  def lower = text.toLowerCase()
  if (text.startsWith("Error")) {
    log.error "mqttClientStatus: ${text}"
    sendEvent(name: "connection", value: "disconnected", isStateChange: true, descriptionText: "${device.displayName} disconnected")
    scheduleReconnect()
    return
  }
  log.info "mqttClientStatus: ${text}"
  if (lower.contains("succeeded") || lower.contains("already connected")) {
    onConnected()
  } else if (lower.contains("connected") && !lower.contains("disconnect") && !lower.contains("lost") && !lower.contains("closed") && !lower.contains("fail")) {
    onConnected()
  }
}

def parse(String event) {
  def message
  try {
    message = interfaces.mqtt.parseMessage(event)
  } catch (e) {
    log.error "could not parse MQTT message: ${e.message}"
    return
  }
  if (!message?.topic) return
  def received = message.topic.toString()
  def payload = message.payload == null ? "" : message.payload.toString()
  logDebug("received ${received}")
  getChildDevices()?.each { child ->
    try {
      def filter = child.getDataValue("topic")
      if (filter && topicMatches(filter, received)) deliver(child, received, payload)
    } catch (e) {
      log.error "error delivering to ${child?.displayName}: ${e.message}"
    }
  }
}

def handlerCommand(String id, String commandName) {
  def child = getChildDevice(id)
  if (!child) return
  if (child.getDataValue("handlerType") != "switch") return
  def value = commandName == "on" ? "on" : "off"
  def commandTopic = child.getDataValue("commandTopic")?.trim()
  if (commandTopic) {
    def body = firstToken(child.getDataValue(value == "on" ? "onValue" : "offValue"), value)
    if (!publish(commandTopic, body, child.getDataValue("qos"), false)) {
      log.warn "${child.displayName} not turned ${value}: command was not published"
      return
    }
  }
  child.sendEvent(name: "switch", value: value, descriptionText: "${child.displayName} was turned ${value}")
}

def forceReconnect() {
  cancelReconnect()
  if (mqttConnected()) {
    publishOffline()
    try {
      interfaces.mqtt.disconnect()
    } catch (e) {
      log.warn "disconnect before reconnect failed: ${e.message}"
    }
  }
  openSocket()
}

def openSocket() {
  cancelReconnect()
  def broker = settings?.broker?.trim()
  if (!broker) {
    log.error "broker URL is not set"
    return
  }
  if (!(broker.startsWith("tcp://") || broker.startsWith("ssl://"))) {
    log.error "broker URL must start with tcp:// or ssl://"
    return
  }
  if (brokerPortMissing(broker)) log.warn "broker URL has no port; use tcp://host:1883 or ssl://host:8883"
  def clientId = ensureClientId(false)
  def user = settings?.username?.trim() ?: null
  def pass = user ? settings?.password : null
  def options = [:]
  options.cleanSession = asBool(settings?.cleanSession, true)
  if (asBool(settings?.useLwt, true)) {
    def topic = lwtTopic()
    if (topic) {
      options.lastWillTopic = topic
      options.lastWillQos = clampQos(settings?.lwtQos, 0)
      options.lastWillMessage = settings?.lwtMessage == null ? "disconnected" : settings.lwtMessage.toString()
      options.lastWillRetain = asBool(settings?.lwtRetain, true)
    } else {
      log.warn "last will is enabled but the LWT topic is blank"
    }
  }
  if (broker.startsWith("ssl://")) {
    def hasCert = settings?.clientCertificate?.trim()
    def hasKey = settings?.privateKey?.trim()
    if ((hasCert && !hasKey) || (hasKey && !hasCert)) {
      log.error "client certificate and private key must both be set"
      return
    }
    options.tlsVersion = settings?.tlsVersion ?: "1.2"
    options.ignoreSSLIssues = asBool(settings?.ignoreSSLIssues, false)
    if (settings?.caCertificate?.trim()) options.caCertificate = settings.caCertificate
    if (hasCert) options.clientCertificate = settings.clientCertificate
    if (hasKey) options.privateKey = settings.privateKey
  }
  try {
    // Hubitat takes the options map first (Groovy named-argument convention).
    interfaces.mqtt.connect(options, broker, clientId, user, pass)
    log.info "connecting to ${broker}"
  } catch (e) {
    // Never log e.message here: a MissingMethodException lists every argument, including the password.
    log.error "error connecting to MQTT broker: ${e.class.simpleName}. Check the broker URL, credentials and TLS settings."
    scheduleReconnect()
  }
}

def onConnected() {
  state.retryDelay = 10
  cancelReconnect()
  sendEvent(name: "connection", value: "connected", isStateChange: true, descriptionText: "${device.displayName} connected")
  resubscribe()
  publishBirth()
}

def scheduleReconnect() {
  if (state.reconnect == false) return
  // One failure can report twice (connect throws and an error status arrives); keep the pending retry.
  if (state.reconnectAt && now() < (state.reconnectAt as long)) return
  def delay = clampInt(state.retryDelay, 10, 60)
  def next = delay + 10
  if (next > 60) next = 60
  state.retryDelay = next
  state.reconnectAt = now() + delay * 1000L
  runIn(delay, "scheduledReconnect")
  log.info "reconnecting in ${delay} seconds"
}

def cancelReconnect() {
  unschedule("scheduledReconnect")
  state.remove("reconnectAt")
}

// The broker sends the last will only on an unclean drop, so publish it before a clean disconnect.
def publishOffline() {
  if (!asBool(settings?.useLwt, true)) return
  def topic = lwtTopic()
  if (!topic) return
  def message = settings?.lwtMessage == null ? "disconnected" : settings.lwtMessage.toString()
  try {
    interfaces.mqtt.publish(topic, message, clampQos(settings?.lwtQos, 0) as int, asBool(settings?.lwtRetain, true))
  } catch (e) {
    log.warn "error publishing offline message: ${e.message}"
  }
}

def publishBirth() {
  if (!asBool(settings?.useLwt, true)) return
  def topic = settings?.birthTopic?.trim() ?: lwtTopic()
  def message = settings?.birthMessage == null ? "connected" : settings.birthMessage.toString()
  if (!topic || !message.trim()) return
  try {
    interfaces.mqtt.publish(topic, message, clampQos(settings?.lwtQos, 0) as int, asBool(settings?.birthRetain, true))
    logDebug("published birth to ${topic}")
  } catch (e) {
    log.error "error publishing birth: ${e.message}"
  }
}

def resubscribe() {
  def wanted = [:]
  def failed = false
  getChildDevices()?.each { child ->
    def filter = child.getDataValue("topic")
    if (!filter) return
    def q = clampQos(child.getDataValue("qos"), clampQos(settings?.defaultQos, 1))
    if (!wanted.containsKey(filter) || q > (wanted[filter] as int)) wanted[filter] = q
  }
  def existing = [:]
  (state.subscriptions ?: [:]).each { key, value -> existing[key.toString()] = value }
  existing.keySet().each { filter ->
    if (!wanted.containsKey(filter)) {
      try {
        interfaces.mqtt.unsubscribe(filter)
        log.info "unsubscribed from ${filter}"
      } catch (e) {
        log.error "error unsubscribing from ${filter}: ${e.message}"
      }
    }
  }
  wanted.each { filter, q ->
    try {
      interfaces.mqtt.subscribe(filter, q as int)
      log.info "subscribed to ${filter} qos ${q}"
    } catch (e) {
      failed = true
      log.error "error subscribing to ${filter} qos ${q}: ${e.message}"
    }
  }
  state.subscriptions = wanted
  return !failed
}

def subscribeFilter(String filter, int qos) {
  def q = qos
  getChildDevices()?.each { child ->
    if (child.getDataValue("topic") == filter) {
      def childQos = clampQos(child.getDataValue("qos"), qos)
      if (childQos > q) q = childQos
    }
  }
  try {
    interfaces.mqtt.subscribe(filter, q as int)
    def subs = [:]
    (state.subscriptions ?: [:]).each { key, value -> subs[key.toString()] = value }
    subs[filter] = q
    state.subscriptions = subs
    log.info "subscribed to ${filter} qos ${q}"
  } catch (e) {
    log.error "error subscribing to ${filter} qos ${q}: ${e.message}"
  }
}

def dropSubscriptionIfUnused(String filter) {
  def stillUsed = false
  getChildDevices()?.each { child ->
    if (child.getDataValue("topic") == filter) stillUsed = true
  }
  if (stillUsed) {
    if (mqttConnected()) subscribeFilter(filter, 0)
    return
  }
  if (mqttConnected()) {
    try {
      interfaces.mqtt.unsubscribe(filter)
      log.info "unsubscribed from ${filter}"
    } catch (e) {
      log.error "error unsubscribing from ${filter}: ${e.message}"
    }
  }
  def subs = [:]
  (state.subscriptions ?: [:]).each { key, value ->
    if (key.toString() != filter) subs[key.toString()] = value
  }
  state.subscriptions = subs
}

def deliver(child, String receivedTopic, String rawPayload) {
  def id = child.deviceNetworkId
  def value = extractValue(child, rawPayload ?: "")
  def mapped = mappedState(child, value)
  // Throttling and duplicate suppression never hide a change in the device's switch/contact/motion/presence state.
  def changed = mapped && child.currentValue(mapped.name) != mapped.value
  if (!changed && throttled(child)) return
  def shown = truncate(value)
  if (!changed && childIgnoresDuplicates(child) && lastValues[id] == shown) return
  child.sendEvent(name: "payload", value: shown, isStateChange: true, descriptionText: "${child.displayName} payload updated")
  child.sendEvent(name: "receivedTopic", value: receivedTopic)
  child.sendEvent(name: "timestamp", value: eventTimestamp(), isStateChange: true)
  lastValues[id] = shown
  lastEventTimes[id] = now()
  if (mapped) child.sendEvent(name: mapped.name, value: mapped.value, descriptionText: "${child.displayName} ${mapped.name} is ${mapped.value}")
  else if (child.getDataValue("handlerType") == "temperature") emitTemperature(child, value)
  if (asBool(settings?.txtEnable, true)) log.info "${child.displayName} received ${receivedTopic}"
  logDebug("payload for ${child.displayName}: ${shown.take(200)}")
}

@Field static final Map ENUM_TYPES = [
  switch:   [name: "switch",   onKey: "onValue",      onFallback: "on,true,1,yes",          onEvent: "on",      offKey: "offValue",        offFallback: "off,false,0,no",            offEvent: "off"],
  contact:  [name: "contact",  onKey: "openValue",    onFallback: "open,on,false",          onEvent: "open",    offKey: "closedValue",     offFallback: "closed,off,true",           offEvent: "closed"],
  motion:   [name: "motion",   onKey: "activeValue",  onFallback: "active,on,true,1",       onEvent: "active",  offKey: "inactiveValue",   offFallback: "inactive,off,false,0",      offEvent: "inactive"],
  presence: [name: "presence", onKey: "presentValue", onFallback: "present,home,on,true,1", onEvent: "present", offKey: "notPresentValue", offFallback: "not present,away,off,false,0", offEvent: "not present"]
]

// Returns [name:, value:] for enum handler types, or null when the type has no enum or the payload does not map.
def mappedState(child, String value) {
  def spec = ENUM_TYPES[child.getDataValue("handlerType")]
  if (!spec) return null
  def normalized = value?.trim()?.toLowerCase()
  def mapped = null
  if (childList(child, spec.onKey, spec.onFallback).contains(normalized)) mapped = spec.onEvent
  else if (childList(child, spec.offKey, spec.offFallback).contains(normalized)) mapped = spec.offEvent
  if (!mapped) {
    logDebug("no ${spec.name} mapping for ${child.displayName}")
    return null
  }
  return [name: spec.name, value: mapped]
}

def emitTemperature(child, String value) {
  if (!value?.trim()) return
  try {
    def num = new BigDecimal(value.trim())
    def unit = child.getDataValue("tempUnit")?.trim()
    if (unit != "C" && unit != "F") unit = location?.temperatureScale == "C" ? "C" : "F"
    def symbol = unit == "C" ? "°C" : "°F"
    child.sendEvent(name: "temperature", value: num, unit: symbol, descriptionText: "${child.displayName} temperature is ${num}${symbol}")
  } catch (e) {
    log.warn "temperature payload is not a number on ${child.displayName}"
  }
}

def extractValue(child, String payload) {
  def key = child.getDataValue("jsonKey")?.trim()
  if (!key) return payload
  try {
    def parsed = new groovy.json.JsonSlurper().parseText(payload)
    def value = parsed
    key.split("\\.").each { part ->
      if (value instanceof Map) value = value[part]
      else value = null
    }
    if (value == null) return payload
    return value.toString()
  } catch (e) {
    log.warn "JSON extract failed for ${child.displayName}: ${e.message}"
    return payload
  }
}

def throttled(child) {
  def interval = childMinInterval(child)
  if (interval <= 0) return false
  def last = lastEventTimes[child.deviceNetworkId]
  if (!last) return false
  return (now() - (last as long)) < ((interval as long) * 1000L)
}

def childMinInterval(child) {
  def raw = child.getDataValue("minInterval")
  if (raw != null && raw.toString().trim() != "") return clampInt(raw, 0, 3600)
  return clampInt(settings?.defaultMinInterval, 0, 3600)
}

def childIgnoresDuplicates(child) {
  def raw = child.getDataValue("ignoreDuplicates")
  if (raw == "true") return true
  if (raw == "false") return false
  return asBool(settings?.ignoreDuplicates, false)
}

def childList(child, String key, String fallback) {
  def raw = child.getDataValue(key)?.trim()
  def source = raw ? raw : fallback
  return source.split(",").collect { it.trim().toLowerCase() }.findAll { it }
}

def firstToken(raw, String fallback) {
  def source = raw?.toString()?.trim() ? raw.toString() : fallback
  def token = source.split(",")[0]?.trim()
  return token ?: fallback
}

def topicMatches(filter, topic) {
  if (!filter || topic == null) return false
  def expected = filter.toString()
  def actual = topic.toString()
  if (expected == actual) return true
  def filterParts = expected.split("/", -1).toList()
  def topicParts = actual.split("/", -1).toList()
  def i = 0
  for (; i < filterParts.size(); i++) {
    def part = filterParts[i]
    if (part == "#") return i == filterParts.size() - 1
    if (i >= topicParts.size()) return false
    if (part != "+" && part != topicParts[i]) return false
  }
  return i == topicParts.size()
}

def migrateHandlers() {
  def legacy = state.handlers
  if (legacy instanceof Map) {
    legacy.each { topic, subscription ->
      def id = subscription?.id
      def qos = subscription?.qos
      def child = id ? getChildDevice(id.toString()) : null
      if (child && !child.getDataValue("topic")) {
        child.updateDataValue("topic", topic.toString())
        child.updateDataValue("qos", clampQos(qos, 1).toString())
        child.updateDataValue("handlerType", child.getDataValue("handlerType") ?: "generic")
        child.sendEvent(name: "topic", value: topic.toString())
      }
    }
  }
  state.remove("handlers")
  state.remove("connected")
}

def warnOrphanChildren() {
  getChildDevices()?.each { child ->
    if (!child.getDataValue("topic")) log.warn "${child.displayName} has no topic; use replaceTopic to subscribe it"
  }
}

def findChild(nameOrId, boolean warn) {
  def key = nameOrId?.toString()?.trim()
  if (!key) return null
  def direct = getChildDevice(key)
  if (direct) return direct
  def matches = []
  getChildDevices()?.each { child ->
    if (child.name == key || child.label == key || child.displayName == key) matches << child
  }
  if (matches.size() == 1) return matches[0]
  if (matches.size() > 1) log.warn "multiple handlers named ${key}; use the device network id"
  else if (warn) log.warn "no handler found for ${key}"
  return null
}

def normalizeType(type) {
  switch (type?.toString()?.trim()?.toLowerCase()) {
    case "switch": return "switch"
    case "contact": return "contact"
    case "motion": return "motion"
    case "presence": return "presence"
    case ["temperature", "temp"]: return "temperature"
    case [null, "", "generic", "handler"]: return "generic"
    default:
      log.warn "unknown handler type ${type}; using generic"
      return "generic"
  }
}

def driverNameFor(String handlerType) {
  switch (handlerType) {
    case "switch": return "MQTT Switch Handler"
    case "contact": return "MQTT Contact Handler"
    case "motion": return "MQTT Motion Handler"
    case "presence": return "MQTT Presence Handler"
    case "temperature": return "MQTT Temperature Handler"
    default: return "MQTT Handler"
  }
}

def ensureClientId(boolean writeSetting) {
  def current = settings?.clientId?.trim()
  if (current) {
    state.clientId = current
    return current
  }
  def existing = state.clientId?.toString()?.trim()
  // MQTT 3.1.1 brokers only have to accept client ids of 1-23 characters.
  if (!existing || existing.length() > 23) existing = "hubitat-" + UUID.randomUUID().toString().replace("-", "").take(15)
  state.clientId = existing
  if (writeSetting) device.updateSetting("clientId", [value: existing, type: "text"])
  return existing
}

def lwtTopic() {
  if (settings?.lwtTopic == null) return "hubitat/lwt"
  return settings.lwtTopic.toString().trim()
}

def connectionFingerprint() {
  def parts = [
    settings?.broker, settings?.clientId, settings?.username, settings?.password,
    settings?.useLwt, settings?.lwtTopic, settings?.lwtMessage, settings?.lwtQos,
    settings?.lwtRetain, settings?.birthTopic, settings?.birthMessage, settings?.birthRetain,
    settings?.cleanSession, settings?.tlsVersion, settings?.ignoreSSLIssues,
    settings?.caCertificate, settings?.clientCertificate, settings?.privateKey
  ]
  // SHA-256, so state does not hold a weak hash of the password or private key.
  def joined = parts.collect { it == null ? "" : it.toString() }.join("\u0000")
  return java.security.MessageDigest.getInstance("SHA-256").digest(joined.getBytes("UTF-8")).encodeHex().toString()
}

def mqttConnected() {
  try {
    return interfaces.mqtt.isConnected()
  } catch (e) {
    return false
  }
}

def brokerPortMissing(String broker) {
  def scheme = broker.indexOf("://")
  def rest = scheme >= 0 ? broker.substring(scheme + 3) : broker
  return !rest.contains(":")
}

def eventTimestamp() {
  def tz = location?.timeZone
  if (tz) return new Date().format("yyyy-MM-dd'T'HH:mm:ss.SSSZ", tz)
  return new Date().format("yyyy-MM-dd'T'HH:mm:ss.SSSZ")
}

def truncate(String value) {
  if (value == null) return ""
  if (value.length() <= 1024) return value
  log.warn "payload truncated to 1024 characters"
  return value.substring(0, 1024)
}

def clampQos(value, fallback = 1) {
  def fb = 1
  try {
    if (fallback != null) fb = new BigDecimal(fallback.toString()).intValue()
  } catch (e) {
    fb = 1
  }
  if (fb < 0 || fb > 2) fb = 1
  if (value == null || value.toString().trim() == "" || value.toString() == "null") return fb
  try {
    def q = new BigDecimal(value.toString().trim()).intValue()
    if (q < 0 || q > 2) {
      log.warn "qos ${value} is invalid, using ${fb}"
      return fb
    }
    return q
  } catch (e) {
    log.warn "qos ${value} is invalid, using ${fb}"
    return fb
  }
}

def clampInt(value, int min, int max) {
  if (value == null || value.toString().trim() == "" || value.toString() == "null") return min
  try {
    def n = new BigDecimal(value.toString().trim()).intValue()
    if (n < min) return min
    if (n > max) return max
    return n
  } catch (e) {
    return min
  }
}

def toRetainFlag(value) {
  return asBool(value, false)
}

def asBool(value, boolean fallback) {
  if (value == null) return fallback
  if (value instanceof Boolean) return value
  def text = value.toString().trim().toLowerCase()
  if (!text || text == "null") return fallback
  if (text in ["true", "1", "yes", "on"]) return true
  if (text in ["false", "0", "no", "off"]) return false
  return fallback
}

def logDebug(msg) {
  if (asBool(settings?.logEnable, false)) log.debug "${msg}"
}
