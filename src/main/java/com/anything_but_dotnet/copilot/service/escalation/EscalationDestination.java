package com.anything_but_dotnet.copilot.service.escalation;

@FunctionalInterface
public interface EscalationDestination {

    void deliver(EscalationRecordContext context);
}
