package dev.nathan.sbaagentic.platform.internal.adapter.in.mcp;

import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.server.McpStatelessServerHandler;
import io.modelcontextprotocol.server.transport.WebMvcStatelessServerTransport;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpStatelessServerTransport;
import java.util.List;
import org.springframework.ai.mcp.server.common.autoconfigure.McpServerStatelessAutoConfiguration;
import org.springframework.ai.mcp.server.common.autoconfigure.McpServerStdioDisabledCondition;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import reactor.core.publisher.Mono;

@Configuration(proxyBeanMethods = false)
@Conditional({
    McpServerStdioDisabledCondition.class,
    McpServerStatelessAutoConfiguration.EnabledStatelessServerCondition.class
})
class StatelessTransportConfiguration {
    @Bean
    @Primary
    McpStatelessServerTransport statelessServerTransport(WebMvcStatelessServerTransport web) {
        return new McpStatelessServerTransport() {
            @Override
            public void setMcpHandler(McpStatelessServerHandler handler) {
                web.setMcpHandler(new MethodErrors(handler));
            }

            @Override
            public Mono<Void> closeGracefully() {
                return web.closeGracefully();
            }

            @Override
            public List<String> protocolVersions() {
                return web.protocolVersions();
            }
        };
    }

    record MethodErrors(McpStatelessServerHandler delegate) implements McpStatelessServerHandler {
        @Override
        public Mono<McpSchema.JSONRPCResponse> handleRequest(
                McpTransportContext context, McpSchema.JSONRPCRequest request) {
            // SDK 0.18.2 reports a missing dispatch entry as an unstructured exception.
            return delegate.handleRequest(context, request).onErrorResume(McpError.class, error -> {
                if (error.getJsonRpcError() != null
                        || !("Missing handler for request type: " + request.method()).equals(error.getMessage())) {
                    return Mono.error(error);
                }
                var missing = new McpSchema.JSONRPCResponse.JSONRPCError(
                        McpSchema.ErrorCodes.METHOD_NOT_FOUND, "Method not found", null);

                return Mono.just(new McpSchema.JSONRPCResponse(McpSchema.JSONRPC_VERSION, request.id(), null, missing));
            });
        }

        @Override
        public Mono<Void> handleNotification(McpTransportContext context, McpSchema.JSONRPCNotification notification) {
            return delegate.handleNotification(context, notification);
        }
    }
}
