package net.irisshaders.iris.mixinterface;

public interface VulkanPipelineCacheAccess {
	long iris$getPipelineCache();

	void iris$savePipelineCache(boolean async);
}
